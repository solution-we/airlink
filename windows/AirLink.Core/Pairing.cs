using System.Globalization;
using System.Web;

namespace AirLink.Core;

/// <summary>QR payload: airlink://pair?v=1&amp;h=ip&amp;p=port&amp;s=hex8&amp;t=hex32&amp;e=epochSec</summary>
public sealed record PairingPayload(string Host, int Port, uint Session, byte[] Token, long ExpiresEpochSec)
{
    public string ToUri() => $"airlink://pair?v=1&h={Uri.EscapeDataString(Host)}&p={Port}&s={Session:x8}&t={Hex.To(Token)}&e={ExpiresEpochSec}";
    public bool IsExpired(long nowEpochSec) => nowEpochSec > ExpiresEpochSec;

    public static PairingPayload? Parse(string uri)
    {
        try
        {
            uri = uri.Trim(); if (!uri.StartsWith("airlink://pair?")) return null;
            var q = HttpUtility.ParseQueryString(uri[(uri.IndexOf('?') + 1)..]);
            if (q["v"] != "1") return null;
            var tok = Hex.From(q["t"]!); if (tok.Length != 16) return null;
            return new PairingPayload(q["h"]!, int.Parse(q["p"]!), uint.Parse(q["s"]!, NumberStyles.HexNumber), tok, long.Parse(q["e"]!));
        }
        catch { return null; }
    }
    public static byte[] NewToken() => Crypto.RandomBytes(16);
    public static uint NewSession() => BitConverter.ToUInt32(Crypto.RandomBytes(4)) | 1u;
}
