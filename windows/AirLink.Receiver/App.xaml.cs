using System.Windows;
namespace AirLink.Receiver;
public partial class App : Application
{
    public App() { DispatcherUnhandledException += (_, e) => { Diagnostics.Log("UI error: " + e.Exception); e.Handled = true; }; }
}
public static class Diagnostics
{
    private static readonly object L = new(); public static readonly List<string> Lines = new(); public static event Action<string>? Added;
    public static void Log(string m)
    {
        var line = $"{DateTime.Now:HH:mm:ss}  {m}"; lock (L) { Lines.Add(line); if (Lines.Count > 500) Lines.RemoveAt(0); }
        try { var dir = Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData), "AirLink"); Directory.CreateDirectory(dir); File.AppendAllText(Path.Combine(dir, "airlink.log"), line + Environment.NewLine); } catch { }
        Added?.Invoke(line);
    }
}
