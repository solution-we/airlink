using AirLink.Core;
using System.Net;

// End-to-end receiver check. Usage: AirLink.E2E <relayControlIp> <relayControlPort> <uriFile> <expectedFrames> <timeoutSec> <minDeliveredPct>
var relay = new IPEndPoint(IPAddress.Parse(args[0]), int.Parse(args[1])); string uriFile = args[2]; int expected = int.Parse(args[3]); int timeout = int.Parse(args[4]); double minPct = double.Parse(args[5]);
static int FrameSize(int id, bool key) => key ? 30000 : 2000 + (id % 7) * 1500;
static byte[] FrameBytes(int id, int n) { var b = new byte[n]; for (int i = 0; i < n; i++) b[i] = (byte)((id * 31 + i * 7 + (i >> 8)) & 0xFF); return b; }

long delivered = 0, corrupt = 0, keys = 0, audioBytes = 0, maxId = 0; bool cfgSeen = false; var done = new ManualResetEventSlim();
using var s = new ReceiverSession(relay, 120);
s.Log += m => Console.Error.WriteLine($"[rx] {m}");
s.PairingReady += p => { File.WriteAllText(uriFile + ".tmp", p.ToUri()); File.Move(uriFile + ".tmp", uriFile, true); Console.WriteLine($"RECEIVER pairing ready: {p.ToUri()[..40]}..."); };
s.StateChanged += st => Console.WriteLine($"RECEIVER state -> {st}");
s.ConfigChanged += c => { cfgSeen = true; Console.WriteLine($"RECEIVER config {c.Width}x{c.Height}@{c.Fps} {c.CodecName}"); };
s.AudioChunk += (pcm, pts) => Interlocked.Add(ref audioBytes, pcm.Length);
s.VideoFrame += f =>
{
    int id = (int)f.FrameId; bool ok = f.Data.Length == FrameSize(id, f.Key) && f.Data.AsSpan().SequenceEqual(FrameBytes(id, f.Data.Length));
    // key frames forced by NACK-loss recovery use the key size; delta frames the delta size; both are checked above
    if (!ok) { ok = f.Key && f.Data.Length == FrameSize(id, true) && f.Data.AsSpan().SequenceEqual(FrameBytes(id, f.Data.Length)); }
    if (ok) Interlocked.Increment(ref delivered); else { Interlocked.Increment(ref corrupt); Console.Error.WriteLine($"corrupt frame {id} len {f.Data.Length} key {f.Key}"); }
    if (f.Key) Interlocked.Increment(ref keys); maxId = Math.Max(maxId, id);
    if (id >= expected - 1) done.Set();
};
s.Start();
bool finished = done.Wait(TimeSpan.FromSeconds(timeout)); await Task.Delay(1500);   // let a few feedback windows go out
var snap = s.Snapshot();
Console.WriteLine($"RECEIVER result: delivered={delivered}/{expected} corrupt={corrupt} keyframes={keys} lost={snap.FramesDropped} audioBytes={audioBytes} fps={snap.Fps:F1} kbps={snap.BitrateKbps:F0} rttMs={snap.RttMs:F2} jitterMs={snap.JitterMs:F2} loss%={snap.LossPercent:F1} relayRx={snap.RelayRx} relayFwd={snap.RelayFwd} relayDrop={snap.RelayDrop}");
double pct = 100.0 * delivered / expected;
bool pass = corrupt == 0 && cfgSeen && pct >= minPct && audioBytes > 0 && snap.RttMs > 0;
Console.WriteLine(pass ? $"RECEIVER PASS ({pct:F1}% frames)" : $"RECEIVER FAIL (frames {pct:F1}%, need {minPct}%, cfg={cfgSeen}, audio={audioBytes}, rtt={snap.RttMs})");
s.EndSession(); return pass ? 0 : 1;
