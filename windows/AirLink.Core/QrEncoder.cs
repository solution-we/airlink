using System.Text;

namespace AirLink.Core;

/// <summary>Minimal QR Code encoder (byte mode, ECC level M, versions 1-12). Dependency-free.</summary>
public static class QrEncoder
{
    // version -> (ecc codewords per block, [(blockCount, dataCodewordsPerBlock)...])
    private static readonly (int Ecc, (int N, int D)[] Groups)[] Tbl =
    {
        (0, Array.Empty<(int, int)>()),
        (10, new[] { (1, 16) }), (16, new[] { (1, 28) }), (26, new[] { (1, 44) }), (18, new[] { (2, 32) }), (24, new[] { (2, 43) }), (16, new[] { (4, 27) }),
        (18, new[] { (4, 31) }), (22, new[] { (2, 38), (2, 39) }), (22, new[] { (3, 36), (2, 37) }), (26, new[] { (4, 43), (1, 44) }), (30, new[] { (1, 50), (4, 51) }), (22, new[] { (6, 36), (2, 37) }),
    };
    private static readonly int[][] Align =
    {
        Array.Empty<int>(), Array.Empty<int>(), new[] { 6, 18 }, new[] { 6, 22 }, new[] { 6, 26 }, new[] { 6, 30 }, new[] { 6, 34 }, new[] { 6, 22, 38 },
        new[] { 6, 24, 42 }, new[] { 6, 26, 46 }, new[] { 6, 28, 50 }, new[] { 6, 30, 54 }, new[] { 6, 32, 58 },
    };

    /// <summary>Test hook: force a specific mask (0-7) instead of picking the lowest penalty.</summary>
    public static int? ForceMask;

    public static bool[,] Encode(string text)
    {
        var data = Encoding.UTF8.GetBytes(text);
        int v = 1;
        for (; v <= 12; v++) { int cap = Tbl[v].Groups.Sum(g => g.N * g.D); int hdr = v < 10 ? 12 : 20; if ((cap * 8 - hdr) / 8 >= data.Length) break; }
        if (v > 12) throw new ArgumentException("payload too long for QR v12-M");
        var codewords = Interleave(BuildData(data, v), v);
        int size = 17 + 4 * v;
        var mod = new bool[size, size]; var fn = new bool[size, size];
        DrawFunction(mod, fn, v, size);
        Place(mod, fn, codewords, size);
        int best = 0; long bestPen = long.MaxValue; bool[,]? bestM = null;
        for (int m = 0; m < 8; m++)
        {
            var t = (bool[,])mod.Clone(); ApplyMask(t, fn, m, size); DrawFormat(t, m, size);
            long p = ForceMask.HasValue ? (m == ForceMask ? 0 : long.MaxValue - 1) : Penalty(t, size); if (p < bestPen) { bestPen = p; best = m; bestM = t; }
        }
        return bestM!;
    }

    /// <summary>Renders a matrix to a BGRA32 pixel buffer with a 4-module quiet zone.</summary>
    public static byte[] ToBgra(bool[,] m, int scale, out int pixels)
    {
        int n = m.GetLength(0), q = 4, total = (n + 2 * q) * scale; pixels = total; var buf = new byte[total * total * 4];
        Array.Fill(buf, (byte)255);
        for (int y = 0; y < n; y++) for (int x = 0; x < n; x++) if (m[y, x])
            for (int dy = 0; dy < scale; dy++) for (int dx = 0; dx < scale; dx++) { int i = (((y + q) * scale + dy) * total + (x + q) * scale + dx) * 4; buf[i] = buf[i + 1] = buf[i + 2] = 0; }
        return buf;
    }

    private static byte[] BuildData(byte[] d, int v)
    {
        var bits = new List<bool>();
        void Put(int val, int n) { for (int i = n - 1; i >= 0; i--) bits.Add(((val >> i) & 1) != 0); }
        Put(4, 4); Put(d.Length, v < 10 ? 8 : 16); foreach (var b in d) Put(b, 8);
        int cap = Tbl[v].Groups.Sum(g => g.N * g.D) * 8;
        Put(0, Math.Min(4, cap - bits.Count)); while (bits.Count % 8 != 0) bits.Add(false);
        var res = new List<byte>();
        for (int i = 0; i < bits.Count; i += 8) { int b = 0; for (int j = 0; j < 8; j++) b = (b << 1) | (bits[i + j] ? 1 : 0); res.Add((byte)b); }
        for (int pad = 0xEC; res.Count < cap / 8; pad ^= 0xEC ^ 0x11) res.Add((byte)pad);
        return res.ToArray();
    }

    private static byte[] Interleave(byte[] data, int v)
    {
        var (ecc, groups) = Tbl[v]; var blocks = new List<byte[]>(); var eccs = new List<byte[]>(); int o = 0;
        foreach (var (n, dlen) in groups) for (int i = 0; i < n; i++) { var blk = data[o..(o + dlen)]; o += dlen; blocks.Add(blk); eccs.Add(RsEncode(blk, ecc)); }
        var outp = new List<byte>(); int maxD = blocks.Max(b => b.Length);
        for (int i = 0; i < maxD; i++) foreach (var b in blocks) if (i < b.Length) outp.Add(b[i]);
        for (int i = 0; i < ecc; i++) foreach (var e in eccs) outp.Add(e[i]);
        return outp.ToArray();
    }

    private static readonly byte[] Exp = new byte[512]; private static readonly int[] Log = new int[256];
    static QrEncoder() { int x = 1; for (int i = 0; i < 255; i++) { Exp[i] = (byte)x; Log[x] = i; x <<= 1; if (x >= 256) x ^= 0x11D; } for (int i = 255; i < 512; i++) Exp[i] = Exp[i - 255]; }
    private static int Mul(int a, int b) => a == 0 || b == 0 ? 0 : Exp[Log[a] + Log[b]];
    private static byte[] RsEncode(byte[] data, int degree)
    {
        var gen = new int[degree + 1]; gen[0] = 1;
        for (int i = 0; i < degree; i++) { for (int j = degree; j >= 1; j--) gen[j] = gen[j - 1] ^ Mul(gen[j], Exp[i]); gen[0] = Mul(gen[0], Exp[i]); }
        // gen is stored low->high; compute remainder with high->low order
        var g = gen.Reverse().ToArray(); // g[0]=1 leading
        var rem = new int[degree];
        foreach (var b in data)
        {
            int f = b ^ rem[0]; for (int i = 0; i < degree - 1; i++) rem[i] = rem[i + 1]; rem[degree - 1] = 0;
            for (int i = 0; i < degree; i++) rem[i] ^= Mul(g[i + 1], f);
        }
        return rem.Select(x => (byte)x).ToArray();
    }

    private static void Set(bool[,] m, bool[,] fn, int x, int y, bool dark) { m[y, x] = dark; fn[y, x] = true; }
    private static void DrawFunction(bool[,] m, bool[,] fn, int v, int size)
    {
        for (int i = 0; i < size; i++) { Set(m, fn, 6, i, i % 2 == 0); Set(m, fn, i, 6, i % 2 == 0); }
        void Finder(int cx, int cy) { for (int dy = -4; dy <= 4; dy++) for (int dx = -4; dx <= 4; dx++) { int xx = cx + dx, yy = cy + dy; if (xx >= 0 && xx < size && yy >= 0 && yy < size) Set(m, fn, xx, yy, Math.Max(Math.Abs(dx), Math.Abs(dy)) is not (2 or 4)); } }
        Finder(3, 3); Finder(size - 4, 3); Finder(3, size - 4);
        var pos = Align[v]; int last = pos.Length - 1;
        for (int i = 0; i < pos.Length; i++) for (int j = 0; j < pos.Length; j++)
        {
            if ((i == 0 && j == 0) || (i == 0 && j == last) || (i == last && j == 0)) continue;
            for (int dy = -2; dy <= 2; dy++) for (int dx = -2; dx <= 2; dx++) Set(m, fn, pos[i] + dx, pos[j] + dy, Math.Max(Math.Abs(dx), Math.Abs(dy)) != 1);
        }
        DrawFormat(m, 0, size, reserveOnly: fn);
        if (v >= 7)
        {
            int rem = v; for (int i = 0; i < 12; i++) rem = (rem << 1) ^ ((rem >> 11) * 0x1F25);
            int bits = (v << 12) | rem;
            for (int i = 0; i < 18; i++) { bool b = ((bits >> i) & 1) != 0; int a = size - 11 + i % 3, c = i / 3; Set(m, fn, a, c, b); Set(m, fn, c, a, b); }
        }
    }

    private static void DrawFormat(bool[,] m, int mask, int size, bool[,]? reserveOnly = null)
    {
        int data = (0 << 3) | mask;   // ECC level M = 00
        int rem = data; for (int i = 0; i < 10; i++) rem = (rem << 1) ^ ((rem >> 9) * 0x537);
        int bits = ((data << 10) | rem) ^ 0x5412;
        bool B(int i) => ((bits >> i) & 1) != 0;
        void S(int x, int y, bool d) { m[y, x] = d; if (reserveOnly != null) reserveOnly[y, x] = true; }
        for (int i = 0; i <= 5; i++) S(8, i, B(i));
        S(8, 7, B(6)); S(8, 8, B(7)); S(7, 8, B(8));
        for (int i = 9; i < 15; i++) S(14 - i, 8, B(i));
        for (int i = 0; i < 8; i++) S(size - 1 - i, 8, B(i));
        for (int i = 8; i < 15; i++) S(8, size - 15 + i, B(i));
        S(8, size - 8, true);
    }

    private static void Place(bool[,] m, bool[,] fn, byte[] cw, int size)
    {
        int i = 0;
        for (int right = size - 1; right >= 1; right -= 2)
        {
            if (right == 6) right = 5;
            for (int vert = 0; vert < size; vert++) for (int j = 0; j < 2; j++)
            {
                int x = right - j; bool up = ((right + 1) & 2) == 0; int y = up ? size - 1 - vert : vert;
                if (!fn[y, x] && i < cw.Length * 8) { m[y, x] = ((cw[i >> 3] >> (7 - (i & 7))) & 1) != 0; i++; }
            }
        }
    }

    private static void ApplyMask(bool[,] m, bool[,] fn, int mask, int size)
    {
        for (int y = 0; y < size; y++) for (int x = 0; x < size; x++)
        {
            if (fn[y, x]) continue;
            bool inv = mask switch
            {
                0 => (x + y) % 2 == 0, 1 => y % 2 == 0, 2 => x % 3 == 0, 3 => (x + y) % 3 == 0, 4 => (x / 3 + y / 2) % 2 == 0,
                5 => x * y % 2 + x * y % 3 == 0, 6 => (x * y % 2 + x * y % 3) % 2 == 0, _ => ((x + y) % 2 + x * y % 3) % 2 == 0
            };
            if (inv) m[y, x] = !m[y, x];
        }
    }

    private static long Penalty(bool[,] m, int n)
    {
        long p = 0;
        for (int pass = 0; pass < 2; pass++)
            for (int a = 0; a < n; a++)
            {
                int run = 1;
                for (int b = 1; b < n; b++)
                {
                    bool cur = pass == 0 ? m[a, b] : m[b, a], prev = pass == 0 ? m[a, b - 1] : m[b - 1, a];
                    if (cur == prev) { run++; if (run == 5) p += 3; else if (run > 5) p++; } else run = 1;
                }
            }
        for (int y = 0; y < n - 1; y++) for (int x = 0; x < n - 1; x++) if (m[y, x] == m[y, x + 1] && m[y, x] == m[y + 1, x] && m[y, x] == m[y + 1, x + 1]) p += 3;
        // N3: finder-like 1:1:3:1:1 patterns with 4 light modules on one side (+40 each), as in ISO 18004
        for (int pass = 0; pass < 2; pass++)
            for (int a = 0; a < n; a++)
                for (int b = 0; b + 7 <= n; b++)
                {
                    bool M(int k) => pass == 0 ? m[a, b + k] : m[b + k, a];
                    if (!(M(0) && !M(1) && M(2) && M(3) && M(4) && !M(5) && M(6))) continue;
                    bool Light(int from, int to) { for (int k = from; k < to; k++) { if (k < 0 || k >= n - b) continue; if (M(k)) return false; } return true; }
                    if (Light(-4, 0) || Light(7, 11)) p += 40;
                }
        int dark = 0; foreach (var b in m) if (b) dark++;
        p += (long)(Math.Abs(dark * 20 - n * n * 10) / (n * n)) * 10;
        return p;
    }
}
