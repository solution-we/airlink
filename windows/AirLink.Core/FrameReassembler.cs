namespace AirLink.Core;

public sealed record EncodedFrame(byte[] Data, bool Key, long PtsUs, uint FrameId, long FirstPacketMs);

/// <summary>
/// Reassembles video fragments into frames, in order, with minimal queueing.
/// Loss handling: NACK missing fragments; if a frame cannot be completed within MaxWaitMs it is skipped,
/// the stream is flagged undecodable until the next key frame, and a key frame is requested.
/// </summary>
public sealed class FrameReassembler
{
    private sealed class Asm
    {
        public byte[]?[] Frags = Array.Empty<byte[]?>(); public int Got, Count; public bool Key; public long Pts, FirstMs, LastMs, LastNackMs = -1000; public int NackCount, MaxIdx;
    }

    private readonly Dictionary<uint, Asm> pending = new();
    private uint next; private bool synced, waitingForKey; private long gapSinceMs = -1, lastKeyReqMs = -10_000;
    public int NackDelayMs = 6, MaxWaitMs = 70, MaxNackRounds = 4, MaxPending = 256, NackIntervalMs = 12;

    public event Action<EncodedFrame>? FrameReady;
    public event Action<List<(uint Frame, int Frag)>>? NackRequest;
    public event Action? KeyframeRequest;

    public long FramesDelivered, FramesLost, FramesDiscardedAwaitingKey, NacksSent;
    public bool Synced => synced;

    public void Reset() { lock (pending) { pending.Clear(); synced = false; waitingForKey = false; gapSinceMs = -1; } }

    public void Push(Header h, ReadOnlySpan<byte> payload, long nowMs)
    {
        lock (pending)
        {
            if (!synced)
            {
                if (!h.IsKey) return;           // can only start decoding at a key frame
                next = h.FrameId; synced = true; waitingForKey = false; pending.Clear();
            }
            int diff = (int)(h.FrameId - next);
            if (diff < 0) return;               // late or duplicate
            if (diff > MaxPending) { ForceResync(nowMs); return; }
            if (!pending.TryGetValue(h.FrameId, out var a))
            {
                a = new Asm { Frags = new byte[]?[h.FragCount], Count = h.FragCount, Key = h.IsKey, Pts = h.PtsUs, FirstMs = nowMs, LastMs = nowMs };
                pending[h.FrameId] = a;
            }
            if (h.FragCount != a.Count || a.Frags[h.FragIdx] != null) return;
            a.Frags[h.FragIdx] = payload.ToArray(); a.Got++; a.LastMs = nowMs; if (h.FragIdx > a.MaxIdx) a.MaxIdx = h.FragIdx;
            if (h.IsKey) a.Key = true;
            Deliver(nowMs);
        }
    }

    private void Deliver(long nowMs)
    {
        while (pending.TryGetValue(next, out var a) && a.Got == a.Count)
        {
            pending.Remove(next); uint id = next; next++; gapSinceMs = -1;
            if (waitingForKey && !a.Key) { FramesDiscardedAwaitingKey++; continue; }
            if (a.Key) waitingForKey = false;
            int total = 0; foreach (var f in a.Frags) total += f!.Length;
            var data = new byte[total]; int o = 0; foreach (var f in a.Frags) { f!.CopyTo(data, o); o += f.Length; }
            FramesDelivered++;
            FrameReady?.Invoke(new EncodedFrame(data, a.Key, a.Pts, id, a.FirstMs));
        }
    }

    private void ForceResync(long nowMs) { pending.Clear(); synced = false; RequestKey(nowMs); }
    private void RequestKey(long nowMs) { if (nowMs - lastKeyReqMs >= 400) { lastKeyReqMs = nowMs; KeyframeRequest?.Invoke(); } }

    /// <summary>Call every few ms.</summary>
    public void Tick(long nowMs, long rttMs = 0)
    {
        List<(uint, int)>? nacks = null;
        lock (pending)
        {
            if (!synced) return;
            if (waitingForKey)
            {   // jump ahead to the oldest complete key frame, if one is already here
                uint best = 0; bool found = false;
                foreach (var (id, a) in pending) if (a.Key && a.Got == a.Count && (!found || (int)(id - best) < 0)) { best = id; found = true; }
                if (found) { foreach (var k in pending.Keys.Where(k => (int)(k - best) < 0).ToList()) pending.Remove(k); next = best; Deliver(nowMs); }
                RequestKey(nowMs);
            }
            if (pending.Count == 0) { gapSinceMs = -1; return; }
            uint highest = next; foreach (var k in pending.Keys) if ((int)(k - highest) > 0) highest = k;
            bool nextComplete = pending.TryGetValue(next, out var cur) && cur.Got == cur.Count;
            // how long has the stream been stalled on `next`? measured from when it (or something newer) first arrived
            long since = cur?.FirstMs ?? long.MaxValue; if (cur == null) foreach (var a in pending.Values) since = Math.Min(since, a.FirstMs);
            if (!nextComplete)
            {
                long limit = (cur?.Key ?? false) ? MaxWaitMs * 3 : MaxWaitMs;   // key frames are large and legitimately take longer
                if (nowMs - since > limit)
                {   // give up on this frame
                    pending.Remove(next); next++; FramesLost++; waitingForKey = true;
                    RequestKey(nowMs); Deliver(nowMs); return;
                }
            }
            gapSinceMs = nextComplete ? -1 : since;
            int interval = (int)Math.Max(NackIntervalMs, rttMs);
            for (uint id = next; (int)(id - highest) <= 0 && (nacks?.Count ?? 0) < 150; id++)
            {
                if (!pending.TryGetValue(id, out var a))
                {   // entire frame unseen: ask for fragment 0 only after something newer exists
                    if ((int)(id - highest) < 0 && nowMs - gapSinceMs >= NackDelayMs && NackRound(id, nowMs, interval)) (nacks ??= new()).Add((id, 0));
                    continue;
                }
                if (a.Got == a.Count || nowMs - a.LastMs < NackDelayMs || a.NackCount >= MaxNackRounds || nowMs - a.LastNackMs < interval) continue;
                bool later = (int)(highest - id) > 0;     // a newer frame has started arriving => tail fragments are really missing
                bool any = false;
                for (int i = 0; i < a.Count; i++) if (a.Frags[i] == null && (later || i < a.MaxIdx)) { (nacks ??= new()).Add((id, i)); any = true; }
                if (any) { a.LastNackMs = nowMs; a.NackCount++; }
            }
        }
        if (nacks is { Count: > 0 }) { NacksSent += nacks.Count; NackRequest?.Invoke(nacks); }
    }

    private readonly Dictionary<uint, (long, int)> ghostRounds = new();
    private bool NackRound(uint id, long now, int interval)
    {
        if (ghostRounds.TryGetValue(id, out var g)) { if (now - g.Item1 < interval || g.Item2 >= MaxNackRounds) return false; ghostRounds[id] = (now, g.Item2 + 1); }
        else ghostRounds[id] = (now, 1);
        if (ghostRounds.Count > 512) ghostRounds.Clear();
        return true;
    }
}
