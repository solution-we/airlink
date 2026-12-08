using System.Buffers.Binary;
using System.Diagnostics;
using System.Net;
using System.Net.Sockets;
using System.Text;

namespace AirLink.Core;

public enum LinkState { Connecting, WaitingForPhone, Streaming, PhoneLost, RelayLost, PairingExpired, Stopped }

/// <summary>
/// PC side of AirLink: opens a pairing session on the relay (Phone B) over the USB network, exposes the QR payload,
/// then receives video/audio forwarded by the relay and sends feedback, NACKs, pings and control commands back.
/// </summary>
public sealed class ReceiverSession : IDisposable
{
    private readonly IPEndPoint relayControl;
    private readonly Stopwatch clock = Stopwatch.StartNew();
    private readonly byte[] token; private readonly uint sessionId;
    private readonly UdpClient udp = new(new IPEndPoint(IPAddress.Any, 0));
    private readonly CancellationTokenSource cts = new();
    private readonly FrameReassembler reasm = new();
    private readonly RxStats stats = new();
    private readonly object sendLock = new();
    private byte[]? key; private IPEndPoint? relayFeedback; private StreamWriter? ctlWriter;
    private uint txSeq; private StreamConfig? config; private long lastAudioSeq = -1;
    private long relayRx, relayFwd, relayDrop; private LinkState state = LinkState.Connecting; private readonly int ttlSec;
    private Task? rxTask, ctlTask, tickTask;

    public PairingPayload? Pairing { get; private set; }
    public LinkState State => state;
    public event Action<PairingPayload>? PairingReady;
    public event Action<LinkState>? StateChanged;
    public event Action<StreamConfig>? ConfigChanged;
    public event Action<EncodedFrame>? VideoFrame;
    public event Action<byte[], long>? AudioChunk;
    public event Action<string>? Log;
    public long NowMs => clock.ElapsedMilliseconds;

    public ReceiverSession(IPEndPoint relayControl, int pairingTtlSeconds = 120)
    {
        this.relayControl = relayControl; ttlSec = pairingTtlSeconds; token = PairingPayload.NewToken(); sessionId = PairingPayload.NewSession();
        reasm.FrameReady += f => { stats.OnFrameDelivered(); VideoFrame?.Invoke(f); };
        reasm.NackRequest += SendNack;
        reasm.KeyframeRequest += () => SendControl(new byte[] { Wire.CmdKeyframe });
    }

    public void Start()
    {
        stats.Start(NowMs);
        rxTask = Task.Run(RxLoop); ctlTask = Task.Run(ControlLoop); tickTask = Task.Run(TickLoop);
    }

    private void SetState(LinkState s) { if (state == s) return; state = s; StateChanged?.Invoke(s); }

    // ---- control channel (TCP to relay over USB network) ----
    private async Task ControlLoop()
    {
        bool first = true;
        while (!cts.IsCancellationRequested)
        {
            try
            {
                using var tcp = new TcpClient(); tcp.NoDelay = true;
                await tcp.ConnectAsync(relayControl.Address, relayControl.Port, cts.Token);
                using var rd = new StreamReader(tcp.GetStream(), Encoding.ASCII); var wr = new StreamWriter(tcp.GetStream(), Encoding.ASCII) { NewLine = "\n", AutoFlush = true };
                lock (sendLock) ctlWriter = wr;
                int udpPort = ((IPEndPoint)udp.Client.LocalEndPoint!).Port;
                await wr.WriteLineAsync($"OPEN session={sessionId:x8} token={Hex.To(token)} ttl={ttlSec} udp={udpPort}");
                long expires = DateTimeOffset.UtcNow.ToUnixTimeSeconds() + ttlSec;
                string? line;
                while ((line = await rd.ReadLineAsync(cts.Token)) != null) HandleControlLine(line, ref first, expires);
                Log?.Invoke("relay closed control connection");
            }
            catch (OperationCanceledException) { break; }
            catch (Exception e) { Log?.Invoke($"relay control error: {e.Message}"); }
            lock (sendLock) ctlWriter = null;
            if (cts.IsCancellationRequested) break;
            if (state != LinkState.PairingExpired) SetState(LinkState.RelayLost);
            try { await Task.Delay(1000, cts.Token); } catch { break; }
        }
    }

    private void HandleControlLine(string line, ref bool first, long expiresEpoch)
    {
        var parts = line.Trim().Split(' ', StringSplitOptions.RemoveEmptyEntries); if (parts.Length == 0) return;
        var kv = parts.Skip(1).Where(p => p.Contains('=')).ToDictionary(p => p[..p.IndexOf('=')], p => p[(p.IndexOf('=') + 1)..]);
        switch (parts[0])
        {
            case "OK" when kv.ContainsKey("hotspot"):
                relayFeedback = new IPEndPoint(IPAddress.Parse(kv["usbip"]), int.Parse(kv["fb"]));
                if (Pairing == null)
                {
                    Pairing = new PairingPayload(kv["hotspot"], int.Parse(kv["port"]), sessionId, token, expiresEpoch);
                    SetState(LinkState.WaitingForPhone); PairingReady?.Invoke(Pairing);
                }
                else if (key != null) SetState(LinkState.Streaming); else SetState(LinkState.WaitingForPhone);
                break;
            case "ESTABLISHED":
                key = Crypto.SessionKey(token, sessionId, Hex.From(kv["sn"]), Hex.From(kv["rn"]));
                reasm.Reset(); stats.ResetStream(); lastAudioSeq = -1; config = null;
                Log?.Invoke($"phone connected: {kv.GetValueOrDefault("sender")}"); SetState(LinkState.Streaming);
                break;
            case "SENDER_LOST": SetState(LinkState.PhoneLost); break;
            case "EXPIRED": if (key == null) SetState(LinkState.PairingExpired); break;
            case "STATS":
                relayRx = long.Parse(kv["rx"]); relayFwd = long.Parse(kv["fwd"]); relayDrop = long.Parse(kv["drop"]);
                if (state == LinkState.PhoneLost && key != null) SetState(LinkState.Streaming);
                break;
        }
    }

    // ---- data path ----
    private async Task RxLoop()
    {
        while (!cts.IsCancellationRequested)
        {
            UdpReceiveResult r;
            try { r = await udp.ReceiveAsync(cts.Token); } catch (OperationCanceledException) { break; } catch (SocketException) { if (cts.IsCancellationRequested) break; continue; } catch (ObjectDisposedException) { break; }
            try { OnDatagram(r.Buffer); } catch (Exception e) { Log?.Invoke($"rx error: {e.Message}"); }
        }
    }

    private void OnDatagram(byte[] pkt)
    {
        var k = key; if (k == null) return;
        var h = Packets.Parse(pkt); if (h == null || h.Session != sessionId || !Crypto.Verify(k, pkt)) return;
        long now = NowMs; var payload = Packets.Payload(pkt, h);
        switch (h.Type)
        {
            case Wire.TVideo:
                if (config == null) return;
                stats.OnVideoPacket(h.Seq, pkt.Length, now);
                if (h.FragIdx == 0) stats.OnFrameFirstPacket(h.PtsUs, now * 1000);
                reasm.Push(h, payload, now);
                break;
            case Wire.TConfig:
                var c = StreamConfig.Decode(payload); if (c == null) return;
                if (config == null || c.ConfigId != config.ConfigId) { config = c; reasm.Reset(); stats.ResetStream(); ConfigChanged?.Invoke(c); SendControl(new byte[] { Wire.CmdKeyframe }); }
                break;
            case Wire.TAudio:
                stats.OnAudioBytes(pkt.Length);
                if (lastAudioSeq >= 0)
                {
                    int d = (int)(h.Seq - (uint)lastAudioSeq);
                    if (d <= 0) return;
                    if (d > 1 && d < 50) { var silence = new byte[(d - 1) * h.PayloadLen]; AudioChunk?.Invoke(silence, h.PtsUs); }
                }
                lastAudioSeq = h.Seq; AudioChunk?.Invoke(payload.ToArray(), h.PtsUs);
                break;
            case Wire.TPong:
                if (payload.Length >= 8) { long sent = BinaryPrimitives.ReadInt64BigEndian(payload); stats.OnRtt((clock.Elapsed.TotalMilliseconds * 1000 - sent) / 1000.0); }
                break;
        }
    }

    private async Task TickLoop()
    {
        long lastPing = 0, lastCfgWarn = 0;
        using var timer = new PeriodicTimer(TimeSpan.FromMilliseconds(5));
        try
        {
            while (await timer.WaitForNextTickAsync(cts.Token))
            {
                long now = NowMs; reasm.Tick(now, (long)stats.RttMs);
                if (stats.Roll(now)) SendFeedback();
                if (key != null && now - lastPing >= 500) { lastPing = now; var p = new byte[8]; BinaryPrimitives.WriteInt64BigEndian(p, (long)(clock.Elapsed.TotalMilliseconds * 1000)); SendPacket(Wire.TPing, p); }
                if (key != null && config == null && now - lastCfgWarn > 2000) { lastCfgWarn = now; SendControl(new byte[] { Wire.CmdKeyframe }); }
            }
        }
        catch (OperationCanceledException) { }
    }

    // ---- sending back toward the phone ----
    private void SendPacket(int type, byte[] payload)
    {
        var k = key; var to = relayFeedback; if (k == null || to == null) return;
        byte[] pkt; lock (sendLock) pkt = Packets.Build(k, new Header { Type = type, Session = sessionId, Seq = txSeq++, PayloadLen = payload.Length }, payload);
        try { udp.Client.SendTo(pkt, to); } catch (Exception e) { Log?.Invoke($"send error: {e.Message}"); }
    }
    private void SendFeedback()
    {
        var f = new Feedback(stats.LastLossPermille, (uint)(stats.JitterMs * 1000), (uint)stats.BitrateKbps, (uint)(stats.RttMs * 1000), (int)reasm.FramesLost, (int)(stats.DecodeMs * 10));
        SendPacket(Wire.TFeedback, f.Encode());
    }
    private void SendNack(List<(uint Frame, int Frag)> list)
    {
        var p = new byte[list.Count * 6]; int o = 0;
        foreach (var (f, g) in list) { BinaryPrimitives.WriteUInt32BigEndian(p.AsSpan(o), f); BinaryPrimitives.WriteUInt16BigEndian(p.AsSpan(o + 4), (ushort)g); o += 6; }
        SendPacket(Wire.TNack, p);
    }
    public void SendControl(byte[] payload) => SendPacket(Wire.TControl, payload);
    public void RequestKeyframe() => SendControl(new byte[] { Wire.CmdKeyframe });
    public void SetMuted(bool muted) => SendControl(new byte[] { Wire.CmdMute, (byte)(muted ? 1 : 0) });
    public void SetMicEnabled(bool on) => SendControl(new byte[] { Wire.CmdMic, (byte)(on ? 1 : 0) });
    /// <summary>mode 0 = Adaptive Maximum; mode 1 = Manual with the given parameters (codec 0 = auto).</summary>
    public void SetQualityMode(bool manual, int width = 0, int height = 0, int fps = 0, int bitrateKbps = 0, int codec = 0)
    {
        var p = new byte[13]; p[0] = Wire.CmdSetMode; p[1] = (byte)(manual ? 1 : 0);
        BinaryPrimitives.WriteUInt16BigEndian(p.AsSpan(2), (ushort)width); BinaryPrimitives.WriteUInt16BigEndian(p.AsSpan(4), (ushort)height); BinaryPrimitives.WriteUInt16BigEndian(p.AsSpan(6), (ushort)fps);
        BinaryPrimitives.WriteUInt32BigEndian(p.AsSpan(8), (uint)bitrateKbps); p[12] = (byte)codec; SendControl(p);
    }
    public void ReportDecode(double ms) => stats.OnDecode(ms);

    public StatsSnapshot Snapshot() => new(config?.Width ?? 0, config?.Height ?? 0, config?.Fps ?? 0, stats.Fps, stats.BitrateKbps, config?.CodecName ?? "-", stats.RttMs, stats.JitterMs,
        reasm.FramesLost, stats.LossPercent, stats.DecodeMs, state.ToString(), relayRx, relayFwd, relayDrop, stats.AudioKbps);

    public void EndSession()
    {
        try { lock (sendLock) { ctlWriter?.WriteLine("CLOSE"); } } catch { }
        Dispose();
    }

    public void Dispose()
    {
        if (cts.IsCancellationRequested) return;
        cts.Cancel(); SetState(LinkState.Stopped); try { udp.Close(); } catch { }
    }
}
