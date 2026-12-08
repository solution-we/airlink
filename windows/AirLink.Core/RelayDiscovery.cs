using System.Net;
using System.Net.NetworkInformation;
using System.Net.Sockets;

namespace AirLink.Core;

/// <summary>
/// Finds Phone B's relay on the USB-tether network. When a PC is USB-tethered, Phone B is the adapter's default gateway,
/// so we probe every IPv4 gateway of every active network adapter for the relay control port.
/// </summary>
public static class RelayDiscovery
{
    public static IEnumerable<IPAddress> CandidateGateways()
    {
        foreach (var ni in NetworkInterface.GetAllNetworkInterfaces())
        {
            if (ni.OperationalStatus != OperationalStatus.Up || ni.NetworkInterfaceType == NetworkInterfaceType.Loopback) continue;
            foreach (var g in ni.GetIPProperties().GatewayAddresses)
                if (g.Address.AddressFamily == AddressFamily.InterNetwork && !g.Address.Equals(IPAddress.Any)) yield return g.Address;
        }
    }

    /// <summary>Returns the first candidate that accepts a TCP connection on the control port, or null.</summary>
    public static async Task<IPEndPoint?> ProbeAsync(IEnumerable<IPAddress> candidates, int port = Wire.DefaultControlPort, int timeoutMs = 600)
    {
        var tasks = candidates.Distinct().Select(async ip =>
        {
            try
            {
                using var c = new TcpClient(); using var cts = new CancellationTokenSource(timeoutMs);
                await c.ConnectAsync(ip, port, cts.Token); return (IPEndPoint?)new IPEndPoint(ip, port);
            }
            catch { return null; }
        }).ToList();
        foreach (var t in tasks) { var r = await t; if (r != null) return r; }
        return null;
    }

    public static Task<IPEndPoint?> FindAsync(int port = Wire.DefaultControlPort) => ProbeAsync(CandidateGateways(), port);
}
