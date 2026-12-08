using System.Buffers.Binary;
using System.Security.Cryptography;
using System.Text;

namespace AirLink.Core;

/// <summary>AirLink wire format v1 (see docs/PROTOCOL.md). Big-endian. Mirrors android/protocol Wire.kt.</summary>
public static class Wire
{
    public const int Magic = 0xA7, HeaderSize = 32, MacSize = 8, MaxPayload = 1200, MaxPacket = HeaderSize + MaxPayload + MacSize;
    public const int TVideo = 1, TAudio = 2, TConfig = 3, THello = 4, THelloAck = 5, TFeedback = 6, TNack = 7, TControl = 8, TPing = 9, TPong = 10, TBye = 11;
    public const int FKey = 1;
    public const int CmdKeyframe = 1, CmdSetMode = 2, CmdMute = 3, CmdMic = 4;
    public const int CodecH264 = 1, CodecHevc = 2, CodecAv1 = 3;
    public const int DefaultControlPort = 48099;
}

public sealed class Header
{
    public int Type, Flags, Aux; public uint Session, Seq, FrameId; public int FragIdx, FragCount = 1, PayloadLen; public long PtsUs;
    public bool IsKey => (Flags & Wire.FKey) != 0;
}

public static class Hex
{
    public static string To(ReadOnlySpan<byte> b) => Convert.ToHexString(b).ToLowerInvariant();
    public static byte[] From(string s) => Convert.FromHexString(s);
}

public static class Crypto
{
    public static byte[] Hmac(byte[] key, params byte[][] parts)
    {
        using var h = IncrementalHash.CreateHMAC(HashAlgorithmName.SHA256, key);
        foreach (var p in parts) h.AppendData(p);
        return h.GetHashAndReset();
    }
    public static byte[] TokenKey(byte[] token) => Hmac(token, Encoding.ASCII.GetBytes("airlink/hello/v1"));
    public static byte[] SessionKey(byte[] token, uint session, byte[] senderNonce, byte[] relayNonce)
    {
        var sid = new byte[4]; BinaryPrimitives.WriteUInt32BigEndian(sid, session);
        return Hmac(token, Encoding.ASCII.GetBytes("airlink/session/v1"), sid, senderNonce, relayNonce);
    }
    public static void Mac8(byte[] key, ReadOnlySpan<byte> data, Span<byte> dest8)
    {
        Span<byte> full = stackalloc byte[32];
        HMACSHA256.HashData(key, data, full);
        full[..Wire.MacSize].CopyTo(dest8);
    }
    public static bool Verify(byte[] key, ReadOnlySpan<byte> pkt)
    {
        int body = pkt.Length - Wire.MacSize; if (body < Wire.HeaderSize) return false;
        Span<byte> exp = stackalloc byte[Wire.MacSize]; Mac8(key, pkt[..body], exp);
        return CryptographicOperations.FixedTimeEquals(exp, pkt[body..]);
    }
    public static byte[] RandomBytes(int n) => RandomNumberGenerator.GetBytes(n);
}

public static class Packets
{
    public static byte[] Build(byte[] key, Header h, ReadOnlySpan<byte> payload)
    {
        if (payload.Length > Wire.MaxPayload) throw new ArgumentException("payload too large");
        var buf = new byte[Wire.HeaderSize + payload.Length + Wire.MacSize]; var s = buf.AsSpan();
        s[0] = Wire.Magic; s[1] = (byte)h.Type; s[2] = (byte)h.Flags; s[3] = (byte)h.Aux;
        BinaryPrimitives.WriteUInt32BigEndian(s[4..], h.Session); BinaryPrimitives.WriteUInt32BigEndian(s[8..], h.Seq); BinaryPrimitives.WriteUInt32BigEndian(s[12..], h.FrameId);
        BinaryPrimitives.WriteUInt16BigEndian(s[16..], (ushort)h.FragIdx); BinaryPrimitives.WriteUInt16BigEndian(s[18..], (ushort)h.FragCount);
        BinaryPrimitives.WriteInt64BigEndian(s[20..], h.PtsUs); BinaryPrimitives.WriteUInt16BigEndian(s[28..], (ushort)payload.Length);
        payload.CopyTo(s[Wire.HeaderSize..]);
        Crypto.Mac8(key, s[..(Wire.HeaderSize + payload.Length)], s[(Wire.HeaderSize + payload.Length)..]);
        return buf;
    }

    public static Header? Parse(ReadOnlySpan<byte> b)
    {
        if (b.Length < Wire.HeaderSize + Wire.MacSize || b[0] != Wire.Magic) return null;
        var h = new Header
        {
            Type = b[1], Flags = b[2], Aux = b[3], Session = BinaryPrimitives.ReadUInt32BigEndian(b[4..]), Seq = BinaryPrimitives.ReadUInt32BigEndian(b[8..]),
            FrameId = BinaryPrimitives.ReadUInt32BigEndian(b[12..]), FragIdx = BinaryPrimitives.ReadUInt16BigEndian(b[16..]), FragCount = BinaryPrimitives.ReadUInt16BigEndian(b[18..]),
            PtsUs = BinaryPrimitives.ReadInt64BigEndian(b[20..]), PayloadLen = BinaryPrimitives.ReadUInt16BigEndian(b[28..])
        };
        if (h.PayloadLen > Wire.MaxPayload || Wire.HeaderSize + h.PayloadLen + Wire.MacSize != b.Length) return null;
        if (h.Type < Wire.TVideo || h.Type > Wire.TBye) return null;
        if (h.FragCount == 0 || h.FragIdx >= h.FragCount) return null;
        return h;
    }
    public static ReadOnlySpan<byte> Payload(byte[] pkt, Header h) => pkt.AsSpan(Wire.HeaderSize, h.PayloadLen);
}

public sealed record StreamConfig(int ConfigId, int Codec, int RotationQuarter, int Width, int Height, int Fps, int BitrateKbps, int AudioSampleRate, int AudioChannels, bool AudioPresent)
{
    public static StreamConfig? Decode(ReadOnlySpan<byte> p)
    {
        if (p.Length < 20) return null;
        return new StreamConfig(BinaryPrimitives.ReadUInt16BigEndian(p), p[2], p[3], BinaryPrimitives.ReadUInt16BigEndian(p[4..]), BinaryPrimitives.ReadUInt16BigEndian(p[6..]),
            BinaryPrimitives.ReadUInt16BigEndian(p[8..]), BinaryPrimitives.ReadInt32BigEndian(p[10..]), BinaryPrimitives.ReadInt32BigEndian(p[14..]), p[18], (p[19] & 1) == 1);
    }
    public byte[] Encode()
    {
        var b = new byte[20]; BinaryPrimitives.WriteUInt16BigEndian(b, (ushort)ConfigId); b[2] = (byte)Codec; b[3] = (byte)RotationQuarter;
        BinaryPrimitives.WriteUInt16BigEndian(b.AsSpan(4), (ushort)Width); BinaryPrimitives.WriteUInt16BigEndian(b.AsSpan(6), (ushort)Height); BinaryPrimitives.WriteUInt16BigEndian(b.AsSpan(8), (ushort)Fps);
        BinaryPrimitives.WriteInt32BigEndian(b.AsSpan(10), BitrateKbps); BinaryPrimitives.WriteInt32BigEndian(b.AsSpan(14), AudioSampleRate); b[18] = (byte)AudioChannels; b[19] = (byte)(AudioPresent ? 1 : 0);
        return b;
    }
    public string CodecName => Codec switch { Wire.CodecH264 => "H.264", Wire.CodecHevc => "HEVC", Wire.CodecAv1 => "AV1", _ => "?" };
}

public sealed record Feedback(int LossPermille, uint JitterUs, uint RxKbps, uint RttUs, int FramesDropped, int DecodeMsX10)
{
    public byte[] Encode()
    {
        var b = new byte[20]; BinaryPrimitives.WriteUInt16BigEndian(b, (ushort)LossPermille); BinaryPrimitives.WriteUInt32BigEndian(b.AsSpan(2), JitterUs);
        BinaryPrimitives.WriteUInt32BigEndian(b.AsSpan(6), RxKbps); BinaryPrimitives.WriteUInt32BigEndian(b.AsSpan(10), RttUs);
        BinaryPrimitives.WriteUInt16BigEndian(b.AsSpan(14), (ushort)Math.Min(FramesDropped, 65535)); BinaryPrimitives.WriteUInt16BigEndian(b.AsSpan(16), (ushort)Math.Min(DecodeMsX10, 65535));
        return b;
    }
}
