using System.Buffers;
using System.Diagnostics;
using AirLink.Core;

namespace AirLink.Receiver;

/// <summary>
/// Decodes the Annex-B / OBU elementary stream with ffmpeg (LGPL build, bundled) in low-latency mode and returns BGRA frames.
/// Hardware decoding (D3D11VA/DXVA) is tried first and the decoder automatically falls back to software if ffmpeg exits early.
/// Frames from the network are queued (bounded); on overflow the queue is flushed and a key frame is requested rather than letting latency build up.
/// </summary>
public sealed class FfmpegDecoder : IDisposable
{
    public sealed record Frame(byte[] Buffer, int Width, int Height);
    public event Action<Frame>? FrameDecoded;
    public event Action<double>? DecodeMs;
    public event Action? NeedKeyframe;
    public event Action<string>? Log;
    public bool HardwareDecode { get; set; } = true;

    private Process? proc; private Thread? reader, writer; private StreamConfig? cfg;
    private readonly Queue<(byte[] Data, long T)> queue = new(); private readonly object qlock = new();
    private readonly Queue<long> inflight = new(); private volatile bool running; private bool needKey; private int framesOut; private bool usingHw;
    private const int MaxQueue = 6;
    private static readonly byte[] AudH264 = { 0, 0, 0, 1, 0x09, 0xF0 }, AudHevc = { 0, 0, 0, 1, 0x46, 0x01, 0x50 };

    public static string? FindFfmpeg()
    {
        var local = Path.Combine(AppContext.BaseDirectory, "ffmpeg", "ffmpeg.exe"); if (File.Exists(local)) return local;
        string exeName = OperatingSystem.IsWindows() ? "ffmpeg.exe" : "ffmpeg";
        foreach (var d in (Environment.GetEnvironmentVariable("PATH") ?? "").Split(Path.PathSeparator)) { try { var p = Path.Combine(d.Trim('"'), exeName); if (File.Exists(p)) return p; } catch { } }
        return null;
    }

    public bool Start(StreamConfig c)
    {
        Stop(); cfg = c; var exe = FindFfmpeg(); if (exe == null) { Log?.Invoke("ffmpeg.exe not found (expected next to AirLink.exe in .\\ffmpeg)"); return false; }
        string fmt = c.Codec switch { Wire.CodecHevc => "hevc", Wire.CodecAv1 => "obu", _ => "h264" };
        usingHw = HardwareDecode;
        var args = $"-hide_banner -loglevel error -nostdin -fflags +discardcorrupt -flags low_delay -probesize 32 -analyzeduration 0 {(usingHw ? "-hwaccel auto " : "")}-f {fmt} -i pipe:0 -an -fps_mode passthrough -f rawvideo -pix_fmt bgra pipe:1";
        var psi = new ProcessStartInfo(exe, args) { RedirectStandardInput = true, RedirectStandardOutput = true, RedirectStandardError = true, UseShellExecute = false, CreateNoWindow = true };
        try { proc = Process.Start(psi); } catch (Exception e) { Log?.Invoke("cannot start ffmpeg: " + e.Message); return false; }
        proc!.ErrorDataReceived += (_, e) => { if (!string.IsNullOrWhiteSpace(e.Data)) Log?.Invoke("ffmpeg: " + e.Data); }; proc.BeginErrorReadLine();
        running = true; needKey = true; framesOut = 0; lock (qlock) { queue.Clear(); inflight.Clear(); }
        var p = proc; int w = c.Width, h = c.Height;
        reader = new Thread(() => ReadLoop(p, w, h)) { IsBackground = true, Name = "ffmpeg-out", Priority = ThreadPriority.AboveNormal }; reader.Start();
        writer = new Thread(() => WriteLoop(p)) { IsBackground = true, Name = "ffmpeg-in" }; writer.Start();
        Log?.Invoke($"decoder started {c.CodecName} {w}x{h} ({(usingHw ? "hardware" : "software")})");
        return true;
    }

    public void Feed(EncodedFrame f)
    {
        lock (qlock)
        {
            if (needKey && !f.Key) return;               // never start/resume decoding mid-GOP
            if (f.Key) needKey = false;
            if (queue.Count >= (framesOut == 0 ? 240 : MaxQueue)) {   // deep queue only while ffmpeg warms up; it then catches up faster than real time
                queue.Clear(); needKey = true; if (!f.Key) { Monitor.PulseAll(qlock); NeedKeyframe?.Invoke(); return; } needKey = false; }
            queue.Enqueue((f.Data, Stopwatch.GetTimestamp())); Monitor.Pulse(qlock);
        }
    }

    private void WriteLoop(Process p)
    {
        try
        {
            var stdin = p.StandardInput.BaseStream;
            while (running && !p.HasExited)
            {
                (byte[] Data, long T) item;
                lock (qlock) { while (queue.Count == 0 && running) Monitor.Wait(qlock, 100); if (!running) return; if (queue.Count == 0) continue; item = queue.Dequeue(); inflight.Enqueue(item.T); }
                stdin.Write(item.Data, 0, item.Data.Length);
                // An Access Unit Delimiter after each frame lets ffmpeg's raw parser emit the frame now instead of waiting for the next one (saves a frame of latency).
                var aud = cfg?.Codec switch { Wire.CodecH264 => AudH264, Wire.CodecHevc => AudHevc, _ => null }; if (aud != null) stdin.Write(aud, 0, aud.Length);
                stdin.Flush();
            }
        }
        catch (Exception e) { if (running) Log?.Invoke("decoder input closed: " + e.Message); }
    }

    private void ReadLoop(Process p, int w, int h)
    {
        int size = w * h * 4; var started = Stopwatch.StartNew();
        try
        {
            var stdout = p.StandardOutput.BaseStream;
            while (running)
            {
                var buf = ArrayPool<byte>.Shared.Rent(size);
                try { stdout.ReadExactly(buf, 0, size); } catch { ArrayPool<byte>.Shared.Return(buf); break; }
                long t; lock (qlock) t = inflight.Count > 0 ? inflight.Dequeue() : 0;
                if (t != 0) DecodeMs?.Invoke((Stopwatch.GetTimestamp() - t) * 1000.0 / Stopwatch.Frequency);
                framesOut++; FrameDecoded?.Invoke(new Frame(buf, w, h));
            }
        }
        catch (Exception e) { if (running) Log?.Invoke("decoder output error: " + e.Message); }
        if (running && framesOut == 0 && usingHw && started.ElapsedMilliseconds < 5000)
        {   // hardware path failed before producing anything: retry in software
            Log?.Invoke("hardware decode failed — falling back to software"); HardwareDecode = false; var c = cfg; if (c != null) ThreadPool.QueueUserWorkItem(_ => { Start(c); NeedKeyframe?.Invoke(); });
        }
    }

    public void Stop()
    {
        running = false; lock (qlock) Monitor.PulseAll(qlock);
        try { proc?.StandardInput.Close(); } catch { }
        try { if (proc is { HasExited: false }) proc.Kill(true); } catch { }
        try { proc?.Dispose(); } catch { } proc = null;
    }
    public void Dispose() => Stop();
}
