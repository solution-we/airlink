using System.Runtime.InteropServices;

namespace AirLink.Receiver;

/// <summary>Plays 48 kHz stereo PCM16 through WinMM (no external audio library). Bounded latency: excess audio is dropped, not queued.</summary>
public sealed class WaveOutPlayer : IDisposable
{
    [StructLayout(LayoutKind.Sequential, Pack = 2)] private struct WaveFormatEx { public ushort Tag, Channels; public uint SamplesPerSec, AvgBytesPerSec; public ushort BlockAlign, BitsPerSample, Size; }
    [StructLayout(LayoutKind.Sequential)] private struct WaveHdr { public IntPtr Data; public uint Length, Recorded; public IntPtr User; public uint Flags, Loops; public IntPtr Next, Reserved; }
    [DllImport("winmm.dll")] private static extern int waveOutOpen(out IntPtr h, uint dev, ref WaveFormatEx f, IntPtr cb, IntPtr inst, uint flags);
    [DllImport("winmm.dll")] private static extern int waveOutPrepareHeader(IntPtr h, IntPtr hdr, int size);
    [DllImport("winmm.dll")] private static extern int waveOutUnprepareHeader(IntPtr h, IntPtr hdr, int size);
    [DllImport("winmm.dll")] private static extern int waveOutWrite(IntPtr h, IntPtr hdr, int size);
    [DllImport("winmm.dll")] private static extern int waveOutReset(IntPtr h);
    [DllImport("winmm.dll")] private static extern int waveOutClose(IntPtr h);
    [DllImport("winmm.dll")] private static extern int waveOutSetVolume(IntPtr h, uint vol);
    private const uint WaveMapper = 0xFFFFFFFF; private const uint WHDR_DONE = 1, WHDR_INQUEUE = 0x10;
    private const int Buffers = 12, BufBytes = 960 * 4;       // 12 x 20 ms
    private const int HdrSize = 48, FlagsOffset = 24;         // x64 WAVEHDR

    private IntPtr h; private readonly IntPtr[] hdrs = new IntPtr[Buffers], datas = new IntPtr[Buffers];
    private readonly byte[] ring = new byte[1 << 20]; private int rHead, rTail, queued; private readonly object l = new(); private Thread? thread; private volatile bool running;
    private float volume = 1f; private bool muted;
    public int SyncOffsetMs { get; set; } = 0;                // extra audio delay for lip-sync tuning

    public bool Start()
    {
        var f = new WaveFormatEx { Tag = 1, Channels = 2, SamplesPerSec = 48000, AvgBytesPerSec = 192000, BlockAlign = 4, BitsPerSample = 16 };
        if (waveOutOpen(out h, WaveMapper, ref f, IntPtr.Zero, IntPtr.Zero, 0) != 0) return false;
        for (int i = 0; i < Buffers; i++)
        {
            datas[i] = Marshal.AllocHGlobal(BufBytes); hdrs[i] = Marshal.AllocHGlobal(HdrSize);
            Marshal.StructureToPtr(new WaveHdr { Data = datas[i], Length = BufBytes }, hdrs[i], false); waveOutPrepareHeader(h, hdrs[i], HdrSize);
            Marshal.WriteInt32(hdrs[i], FlagsOffset, (int)(Marshal.ReadInt32(hdrs[i], FlagsOffset) | WHDR_DONE));
        }
        ApplyVolume(); running = true; thread = new Thread(Pump) { IsBackground = true, Name = "waveout", Priority = ThreadPriority.AboveNormal }; thread.Start(); return true;
    }

    public void Push(byte[] pcm)
    {
        lock (l)
        {
            foreach (var seg in new[] { pcm }) { int n = Math.Min(seg.Length, ring.Length - queued); for (int i = 0; i < n; i++) { ring[rTail] = seg[i]; rTail = (rTail + 1) & (ring.Length - 1); } queued += n; }
            int max = (120 + SyncOffsetMs) * 192; int drop = queued - max;                // bound latency: discard oldest audio
            if (drop > 0) { drop -= drop % 4; rHead = (rHead + drop) & (ring.Length - 1); queued -= drop; }
            Monitor.Pulse(l);
        }
    }
    public void SetVolume(float v) { volume = Math.Clamp(v, 0, 1); ApplyVolume(); }
    public void SetMuted(bool m) { muted = m; ApplyVolume(); }
    private void ApplyVolume() { if (h == IntPtr.Zero) return; uint v = (uint)((muted ? 0 : volume) * 0xFFFF); waveOutSetVolume(h, (v << 16) | v); }

    private void Pump()
    {
        var chunk = new byte[BufBytes]; bool primed = false;
        while (running)
        {
            int free = -1; for (int i = 0; i < Buffers; i++) if ((Marshal.ReadInt32(hdrs[i], FlagsOffset) & WHDR_INQUEUE) == 0) { free = i; break; }
            if (free < 0) { Thread.Sleep(2); continue; }
            lock (l)
            {
                int prefill = (40 + SyncOffsetMs) * 192;
                if (!primed) { if (queued < prefill) { Monitor.Wait(l, 5); continue; } primed = true; }
                if (queued < BufBytes) { primed = false; Monitor.Wait(l, 5); continue; }
                for (int i = 0; i < BufBytes; i++) { chunk[i] = ring[rHead]; rHead = (rHead + 1) & (ring.Length - 1); } queued -= BufBytes;
            }
            Marshal.Copy(chunk, 0, datas[free], BufBytes); Marshal.WriteInt32(hdrs[free], FlagsOffset, (int)(Marshal.ReadInt32(hdrs[free], FlagsOffset) & ~WHDR_DONE));
            waveOutWrite(h, hdrs[free], HdrSize);
        }
    }

    public void Dispose()
    {
        running = false; lock (l) Monitor.PulseAll(l); thread?.Join(300);
        if (h != IntPtr.Zero) { waveOutReset(h); for (int i = 0; i < Buffers; i++) { if (hdrs[i] != IntPtr.Zero) { waveOutUnprepareHeader(h, hdrs[i], HdrSize); Marshal.FreeHGlobal(hdrs[i]); Marshal.FreeHGlobal(datas[i]); } } waveOutClose(h); h = IntPtr.Zero; }
    }
}
