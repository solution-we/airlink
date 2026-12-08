using System.Diagnostics;

namespace AirLink.Core;

public sealed record StatsSnapshot(
    int Width, int Height, int ConfiguredFps, double Fps, double BitrateKbps, string Codec, double RttMs, double JitterMs,
    long FramesDropped, double LossPercent, double DecodeMs, string State, long RelayRx, long RelayFwd, long RelayDrop, double AudioKbps);

/// <summary>Rolling receive statistics, feeding both the overlay and the feedback packets sent to the phone.</summary>
public sealed class RxStats
{
    private readonly object l = new();
    private long winStart, winBytes, winFrames, winExpected, winLost, audioBytes;
    private long prevMax = -1; private double jitterUs; private long lastArrivalUs = long.MinValue, lastPts = long.MinValue;
    public double Fps, BitrateKbps, AudioKbps, LossPercent, JitterMs, RttMs, DecodeMs; public int LastLossPermille;
    public long FramesDropped;

    public void Start(long nowMs) { lock (l) { winStart = nowMs; } }
    public void OnVideoPacket(uint seq, int bytes, long nowMs)
    {
        lock (l)
        {
            winBytes += bytes;
            if (prevMax < 0) { prevMax = seq; winExpected++; return; }
            long d = (int)(seq - (uint)prevMax);
            if (d > 0) { winExpected += d; winLost += d - 1; prevMax = seq; }
        }
    }
    public void OnAudioBytes(int n) { lock (l) audioBytes += n; }
    public void OnFrameFirstPacket(long ptsUs, long arrivalUs)
    {
        lock (l)
        {
            if (lastPts != long.MinValue) { double d = Math.Abs((arrivalUs - lastArrivalUs) - (ptsUs - lastPts)); jitterUs += (d - jitterUs) / 16.0; JitterMs = jitterUs / 1000.0; }
            lastPts = ptsUs; lastArrivalUs = arrivalUs;
        }
    }
    public void OnFrameDelivered() { lock (l) winFrames++; }
    public void OnRtt(double ms) { lock (l) RttMs = RttMs == 0 ? ms : RttMs * 0.7 + ms * 0.3; }
    public void OnDecode(double ms) { lock (l) DecodeMs = DecodeMs == 0 ? ms : DecodeMs * 0.9 + ms * 0.1; }

    /// <summary>Closes the current window if >= 500 ms elapsed; returns true if values were refreshed.</summary>
    public bool Roll(long nowMs)
    {
        lock (l)
        {
            long dt = nowMs - winStart; if (dt < 500) return false;
            double s = dt / 1000.0; Fps = winFrames / s; BitrateKbps = winBytes * 8 / 1000.0 / s; AudioKbps = audioBytes * 8 / 1000.0 / s;
            LastLossPermille = winExpected > 0 ? (int)(winLost * 1000 / winExpected) : 0; LossPercent = LastLossPermille / 10.0;
            winStart = nowMs; winBytes = winFrames = winExpected = winLost = audioBytes = 0; return true;
        }
    }
    public void ResetStream() { lock (l) { prevMax = -1; lastPts = long.MinValue; } }
}
