using AirLink.Core;
using System.Text;

// Dependency-free test runner (no NuGet needed): `dotnet run --project windows/AirLink.Core.Tests`
int passed = 0, failed = 0;
void Check(string name, Action a) { try { a(); passed++; Console.WriteLine($"PASS  {name}"); } catch (Exception e) { failed++; Console.WriteLine($"FAIL  {name}: {e.Message}\n{e.StackTrace}"); } }
void True(bool c, string m = "assert failed") { if (!c) throw new Exception(m); }
void Eq<T>(T a, T b, string m = "") { if (!EqualityComparer<T>.Default.Equals(a, b)) throw new Exception($"expected <{b}> got <{a}> {m}"); }

if (args.Length == 2 && args[0] == "--emit-qr") { EmitQr(args[1]); return 0; }
if (args.Length == 3 && args[0] == "--emit-masks")
{
    Directory.CreateDirectory(args[1]);
    for (int m = 0; m < 8; m++) { QrEncoder.ForceMask = m; var mx = QrEncoder.Encode(args[2]); var px = QrEncoder.ToBgra(mx, 8, out int n);
        using var f = File.Create(Path.Combine(args[1], $"qr{m}.pgm")); f.Write(Encoding.ASCII.GetBytes($"P5\n{n} {n}\n255\n")); var g = new byte[n * n]; for (int k = 0; k < g.Length; k++) g[k] = px[k * 4]; f.Write(g); File.WriteAllText(Path.Combine(args[1], $"qr{m}.txt"), args[2]); }
    return 0;
}

var vec = File.ReadAllLines(Path.Combine(AppContext.BaseDirectory, "vectors.txt")).Select(l => l.Split('=', 2)).ToDictionary(p => p[0], p => p[1]);
byte[] H(string k) => Hex.From(vec[k]);

Check("Kotlin vector: packet parses, MAC verifies, fields match", () =>
{
    var pkt = H("video_packet"); var h = Packets.Parse(pkt)!;
    True(h != null); Eq(h.Type, Wire.TVideo); True(h.IsKey); Eq(h.Session, 0x1234abcdu); Eq(h.Seq, 77u); Eq(h.FrameId, 9u); Eq(h.FragIdx, 2); Eq(h.FragCount, 5); Eq(h.PtsUs, 123456789L); Eq(h.PayloadLen, 64);
    True(Crypto.Verify(H("key"), pkt)); True(Packets.Payload(pkt, h).SequenceEqual(H("payload")));
});
Check("C# builds byte-identical packet to Kotlin", () =>
{
    var mine = Packets.Build(H("key"), new Header { Type = Wire.TVideo, Flags = Wire.FKey, Session = 0x1234abcd, Seq = 77, FrameId = 9, FragIdx = 2, FragCount = 5, PtsUs = 123456789, PayloadLen = 64 }, H("payload"));
    True(mine.SequenceEqual(H("video_packet")), "packet bytes differ");
});
Check("Kotlin vector: token/session key derivation identical", () =>
{
    Eq(Hex.To(Crypto.TokenKey(H("token"))), vec["token_key"]);
    Eq(Hex.To(Crypto.SessionKey(H("token"), 0x0badf00d, H("sender_nonce"), H("relay_nonce"))), vec["session_key"]);
});
Check("Kotlin vector: config + feedback encodings identical", () =>
{
    var c = new StreamConfig(7, Wire.CodecHevc, 1, 2400, 1080, 120, 60000, 48000, 2, true);
    True(c.Encode().SequenceEqual(H("config"))); Eq(StreamConfig.Decode(H("config")), c);
    True(new Feedback(12, 3400, 25000, 18000, 3, 42).Encode().SequenceEqual(H("feedback")));
});
Check("Kotlin vector: pairing URI parses; C# URI identical", () =>
{
    var p = PairingPayload.Parse(vec["pairing_uri"])!; True(p != null); Eq(p.Host, "192.168.43.17"); Eq(p.Port, 48100); Eq(p.Session, 0x0badf00du); Eq(p.ExpiresEpochSec, 2_000_000_000L);
    Eq(p.ToUri(), vec["pairing_uri"]); True(!p.IsExpired(1_999_999_999)); True(p.IsExpired(2_000_000_001));
    True(PairingPayload.Parse("airlink://pair?v=9&h=a&p=1&s=1&t=00&e=1") == null); True(PairingPayload.Parse("garbage") == null);
});
Check("tamper / wrong key / malformed rejected", () =>
{
    var pkt = H("video_packet").ToArray();
    for (int i = 0; i < pkt.Length; i += 7) { var c = (byte[])pkt.Clone(); c[i] ^= 1; True(!Crypto.Verify(H("key"), c) || Packets.Parse(c) == null || i >= pkt.Length, $"byte {i}"); }
    True(!Crypto.Verify(new byte[32], pkt)); True(Packets.Parse(pkt.AsSpan(0, 20)) == null); var b = (byte[])pkt.Clone(); b[0] = 0; True(Packets.Parse(b) == null);
    var badFrag = (byte[])pkt.Clone(); badFrag[16] = 0; badFrag[17] = 9; True(Packets.Parse(badFrag) == null, "fragIdx >= count");
});

// ---- frame reassembler ----
byte[] FrameData(int id, int len) { var d = new byte[len]; new Random(id).NextBytes(d); return d; }
List<(Header h, byte[] p)> Frags(int id, int len, bool key) {
    var d = FrameData(id, len); int n = Math.Max(1, (len + Wire.MaxPayload - 1) / Wire.MaxPayload); var l = new List<(Header, byte[])>();
    for (int i = 0; i < n; i++) { var p = d.Skip(i * Wire.MaxPayload).Take(Wire.MaxPayload).ToArray(); l.Add((new Header { Type = Wire.TVideo, Flags = key ? Wire.FKey : 0, FrameId = (uint)id, FragIdx = i, FragCount = n, PtsUs = id * 16666L, PayloadLen = p.Length }, p)); }
    return l;
}
(FrameReassembler r, List<EncodedFrame> got, List<(uint, int)> nacks, int[] keyReqs) NewR()
{
    var r = new FrameReassembler(); var got = new List<EncodedFrame>(); var nacks = new List<(uint, int)>(); var kr = new int[1];
    r.FrameReady += f => got.Add(f); r.NackRequest += n => nacks.AddRange(n); r.KeyframeRequest += () => kr[0]++;
    return (r, got, nacks, kr);
}
void Feed(FrameReassembler r, IEnumerable<(Header h, byte[] p)> fr, long t) { foreach (var (h, p) in fr) r.Push(h, p, t); }

Check("reassembler: in-order frames delivered intact", () =>
{
    var (r, got, _, _) = NewR(); long t = 0;
    for (int i = 0; i < 10; i++) { Feed(r, Frags(i, 3000, i == 0), t); t += 16; }
    Eq(got.Count, 10); for (int i = 0; i < 10; i++) { True(got[i].Data.SequenceEqual(FrameData(i, 3000))); Eq(got[i].FrameId, (uint)i); }
    True(got[0].Key && !got[1].Key);
});
Check("reassembler: shuffled fragments and duplicates", () =>
{
    var (r, got, _, _) = NewR(); var all = new List<(Header h, byte[] p)>();
    for (int i = 0; i < 20; i++) all.AddRange(Frags(i, 5000, i == 0));
    var rnd = new Random(5); // local shuffle within window of 6 packets keeps reorder realistic
    for (int i = 0; i + 6 <= all.Count; i += 6) { var w = all.GetRange(i, 6).OrderBy(_ => rnd.Next()).ToList(); for (int j = 0; j < 6; j++) all[i + j] = w[j]; }
    long t = 0; foreach (var x in all) { r.Push(x.h, x.p, t); r.Push(x.h, x.p, t); t++; }   // every fragment twice
    Eq(got.Count, 20); for (int i = 0; i < 20; i++) True(got[i].Data.SequenceEqual(FrameData(i, 5000)), $"frame {i}");
});
Check("reassembler: ignores delta frames until first key frame", () =>
{
    var (r, got, _, _) = NewR(); Feed(r, Frags(3, 500, false), 0); Feed(r, Frags(4, 500, false), 1); Eq(got.Count, 0);
    Feed(r, Frags(5, 500, true), 2); Feed(r, Frags(6, 500, false), 3); Eq(got.Count, 2); Eq(got[0].FrameId, 5u);
});
Check("reassembler: lost fragment is NACKed and recovered with no frame loss", () =>
{
    var (r, got, nacks, kr) = NewR(); Feed(r, Frags(0, 500, true), 0);
    var f1 = Frags(1, 4000, false); Feed(r, Frags(1, 4000, false).Where(x => x.h.FragIdx != 2), 16); Feed(r, Frags(2, 500, false), 33);
    r.Tick(40); Eq(got.Count, 1, "frame 1 incomplete, frame 2 must wait"); r.Tick(60);
    True(nacks.Contains((1u, 2)), "missing fragment must be NACKed"); True(!nacks.Any(n => n.Item2 != 2), "only the missing fragment");
    r.Push(f1[2].h, f1[2].p, 62); Eq(got.Count, 3); Eq(r.FramesLost, 0L); Eq(kr[0], 0); True(got[1].Data.SequenceEqual(FrameData(1, 4000)));
});
Check("reassembler: unrecoverable loss -> frame skipped, keyframe requested, recovers on next key", () =>
{
    var (r, got, nacks, kr) = NewR(); Feed(r, Frags(0, 500, true), 0); long t = 16;
    // frame 1 never arrives (fully lost); 2..4 arrive
    for (int i = 2; i <= 4; i++) { Feed(r, Frags(i, 500, false), t); t += 16; }
    for (long x = t; x < t + 200; x += 5) r.Tick(x);
    Eq(r.FramesLost, 1L); True(kr[0] >= 1, "keyframe requested"); True(nacks.Contains((1u, 0)), "ghost frame NACKed (frag 0)");
    int before = got.Count; Feed(r, Frags(5, 500, false), t + 200); Eq(got.Count, before, "P-frames must not be delivered after loss");
    Feed(r, Frags(6, 800, true), t + 220); Feed(r, Frags(7, 500, false), t + 236);
    Eq(got.Count, before + 2); Eq(got[before].FrameId, 6u); True(got[before].Key);
});
Check("reassembler: complete key frame ahead of a gap is used immediately", () =>
{
    var (r, got, _, _) = NewR(); Feed(r, Frags(0, 500, true), 0); Feed(r, Frags(2, 500, false), 16);
    r.Tick(100); r.Tick(110); Eq(r.FramesLost, 1L);                       // frame 1 abandoned
    Feed(r, Frags(9, 3000, true), 130); r.Tick(135);
    True(got.Any(g => g.FrameId == 9 && g.Key), "key frame 9 should be delivered right away");
});
Check("reassembler: huge jump triggers resync + key request", () =>
{
    var (r, got, _, kr) = NewR(); Feed(r, Frags(0, 500, true), 0); Feed(r, Frags(5000, 500, false), 10000);
    Eq(kr[0], 1); Eq(r.Synced, false); Feed(r, Frags(5001, 500, true), 10010); Eq(got.Last().FrameId, 5001u);
});
Check("rx stats: loss, bitrate, fps", () =>
{
    var s = new RxStats(); s.Start(0);
    for (uint q = 0; q < 100; q++) { if (q % 10 == 5) continue; s.OnVideoPacket(q, 1000, q * 5); }
    for (int i = 0; i < 30; i++) s.OnFrameDelivered();
    True(s.Roll(600)); Eq(s.LastLossPermille, 100, "10 of 100 lost");
    True(Math.Abs(s.Fps - 50) < 0.5, $"fps {s.Fps}"); True(Math.Abs(s.BitrateKbps - 90 * 8 / 0.6) < 1, $"kbps {s.BitrateKbps}");
});

// ---- discovery ----
Check("relay discovery finds the listening gateway and ignores dead ones", () =>
{
    var l = new System.Net.Sockets.TcpListener(System.Net.IPAddress.Parse("127.0.0.3"), 0); l.Start(); int port = ((System.Net.IPEndPoint)l.LocalEndpoint).Port;
    var found = RelayDiscovery.ProbeAsync(new[] { System.Net.IPAddress.Parse("127.0.0.9"), System.Net.IPAddress.Parse("127.0.0.3") }, port, 500).GetAwaiter().GetResult();
    True(found != null && found.Address.ToString() == "127.0.0.3" && found.Port == port, "found " + found);
    l.Stop(); True(RelayDiscovery.ProbeAsync(new[] { System.Net.IPAddress.Parse("127.0.0.3") }, port, 300).GetAwaiter().GetResult() == null);
});

// ---- QR ----
Check("QR encoder: valid matrix for pairing URI sizes", () =>
{
    foreach (var s in new[] { "A", vec["pairing_uri"], new string('x', 150), new string('y', 250) })
    { var m = QrEncoder.Encode(s); int n = m.GetLength(0); True((n - 17) % 4 == 0 && n >= 21); True(m[0, 0] && m[0, 6] && m[6, 0] && m[6, 6] && !m[1, 1]); }
});

Console.WriteLine($"\n{passed} passed, {failed} failed"); return failed == 0 ? 0 : 1;

static void EmitQr(string dir)
{
    Directory.CreateDirectory(dir);
    var samples = new List<string> { "A", "airlink://pair?v=1&h=192.168.43.17&p=48100&s=0badf00d&t=000102030405060708090a0b0c0d0e0f&e=2000000000", new string('x', 150), "https://example.com/" + new string('q', 200) };
    for (int i = 0; i < 6; i++) samples.Add(new PairingPayload($"192.168.{i * 7}.{20 + i}", 48100 + i, PairingPayload.NewSession(), PairingPayload.NewToken(), 1_900_000_000 + i).ToUri());
    for (int i = 0; i < samples.Count; i++)
    {
        var m = QrEncoder.Encode(samples[i]); var px = QrEncoder.ToBgra(m, 8, out int n);
        using var f = File.Create(Path.Combine(dir, $"qr{i}.pgm")); f.Write(Encoding.ASCII.GetBytes($"P5\n{n} {n}\n255\n"));
        var gray = new byte[n * n]; for (int k = 0; k < gray.Length; k++) gray[k] = px[k * 4]; f.Write(gray);
        File.WriteAllText(Path.Combine(dir, $"qr{i}.txt"), samples[i]);
    }
}
