using System.Diagnostics;
using AirLink.Core;
using AirLink.Receiver;

// Verifies the real FfmpegDecoder wrapper end to end: ffmpeg encodes a test pattern (H.264 / HEVC), we feed it frame by frame, and check the BGRA output.
// Needs `ffmpeg` on PATH (or .\ffmpeg\ffmpeg.exe on Windows).
var ffmpeg = FfmpegDecoder.FindFfmpeg() ?? throw new Exception("ffmpeg not found");
int fails = 0;
foreach (var (codec, fmt, enc) in new[] { (Wire.CodecH264, "h264", "libx264"), (Wire.CodecHevc, "hevc", "libx265") })
{
    const int W = 640, H = 360, N = 60; var tmp = Path.GetTempFileName();
    var p = Process.Start(new ProcessStartInfo(ffmpeg, $"-y -v error -f lavfi -i testsrc2=size={W}x{H}:rate=30 -frames:v {N} -c:v {enc} -g 30 -bf 0 {(fmt == "hevc" ? "-x265-params log-level=none " : "-tune zerolatency ")}-f {fmt} \"{tmp}\"") { UseShellExecute = false })!; p.WaitForExit();
    var all = File.ReadAllBytes(tmp);
    // split Annex-B into access units at "first slice of a new picture" boundaries: simplest robust route is chunking on AUD-less start codes of VCL NALs
    var aus = new List<(byte[] D, bool Key)>(); var starts = new List<int>();
    for (int i = 0; i + 4 < all.Length; i++) if (all[i] == 0 && all[i + 1] == 0 && all[i + 2] == 1) starts.Add(i);
    int nalType(int s) => fmt == "h264" ? all[s + 3] & 0x1F : (all[s + 3] >> 1) & 0x3F; bool isVcl(int t) => fmt == "h264" ? t is 1 or 5 : t < 32;
    int cur = 0; bool hasVcl = false; int lastStart = 0;
    for (int k = 0; k < starts.Count; k++)
    {
        int t = nalType(starts[k]);
        if (hasVcl && !isVcl(t)) { aus.Add((all[lastStart..(starts[k] > 0 && all[starts[k] - 1] == 0 ? starts[k] - 1 : starts[k])], false)); lastStart = starts[k] > 0 && all[starts[k] - 1] == 0 ? starts[k] - 1 : starts[k]; hasVcl = false; }
        else if (hasVcl && isVcl(t)) { int s = starts[k] > 0 && all[starts[k] - 1] == 0 ? starts[k] - 1 : starts[k]; aus.Add((all[lastStart..s], false)); lastStart = s; hasVcl = true; }
        if (isVcl(t)) hasVcl = true; cur = k;
    }
    aus.Add((all[lastStart..], false));
    aus[0] = (aus[0].D, true);
    for (int i = 1; i < aus.Count; i++) aus[i] = (aus[i].D, aus[i].D.Length > 0 && ContainsIdr(aus[i].D, fmt));
    static bool ContainsIdr(byte[] d, string f) { for (int i = 0; i + 4 < d.Length; i++) if (d[i] == 0 && d[i + 1] == 0 && d[i + 2] == 1) { int t = f == "h264" ? d[i + 3] & 0x1F : (d[i + 3] >> 1) & 0x3F; if (f == "h264" ? t == 5 : t is 19 or 20) return true; } return false; }

    int got = 0, nonBlack = 0; byte[]? first = null; var dec = new FfmpegDecoder { HardwareDecode = false };
    dec.FrameDecoded += f => { got++; if (first == null) { first = f.Buffer.AsSpan(0, f.Width * f.Height * 4).ToArray(); } if (f.Buffer.AsSpan(0, 4096).ToArray().Any(b => b != 0)) nonBlack++; };
    dec.Log += m => Console.WriteLine("  [dec] " + m);
    var cfg = new StreamConfig(1, codec, 0, W, H, 30, 4000, 48000, 2, false);
    if (!dec.Start(cfg)) { Console.WriteLine($"FAIL {fmt}: decoder did not start"); fails++; continue; }
    var sw = Stopwatch.StartNew(); foreach (var (d, k) in aus) { dec.Feed(new EncodedFrame(d, k, 0, 0, 0)); Thread.Sleep(33); }
    while (got < N && sw.ElapsedMilliseconds < 8000) Thread.Sleep(20);
    dec.Dispose();
    // testsrc2 has strongly coloured regions: the decoded picture must contain distinct colours and full alpha
    bool colourful = first != null && Enumerable.Range(0, W * H).Select(i => (first[i * 4], first[i * 4 + 1], first[i * 4 + 2])).Distinct().Count() > 20 && first[3] == 255;
    bool ok = got >= N - 1 && colourful; if (!ok) fails++;
    Console.WriteLine($"{(ok ? "PASS" : "FAIL")}  {fmt}: {aus.Count} access units fed, {got}/{N} BGRA frames decoded, picture valid={colourful}");
}
return fails;
