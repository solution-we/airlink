using System.Buffers;
using System.Net;
using System.Net.NetworkInformation;
using System.Text;
using System.Windows;
using System.Windows.Controls;
using System.Windows.Input;
using System.Windows.Media;
using System.Windows.Media.Imaging;
using System.Windows.Threading;
using AirLink.Core;

namespace AirLink.Receiver;

public partial class MainWindow : Window
{
    private ReceiverSession? session; private readonly FfmpegDecoder decoder = new(); private readonly WaveOutPlayer audio = new();
    private readonly DispatcherTimer uiTimer = new() { Interval = TimeSpan.FromMilliseconds(500) };
    private CancellationTokenSource? connectCts; private WriteableBitmap? bmp; private FfmpegDecoder.Frame? pending; private int renderScheduled, renderedFrames, renderFps;
    private DateTime lastRenderTick = DateTime.UtcNow; private long expiresEpoch; private StreamConfig? currentCfg; private bool cleanMode, audioOk, haveFrame; private WindowState prevState; private WindowStyle prevStyle;

    public MainWindow()
    {
        InitializeComponent();
        CbRes.ItemsSource = new[] { "Native (max)", "2560", "1920", "1600", "1280", "960" }; CbRes.SelectedIndex = 0;
        CbFps.ItemsSource = new[] { "Max supported", "144", "120", "90", "60", "30" }; CbFps.SelectedIndex = 0;
        CbCodec.ItemsSource = new[] { "Auto (best hardware)", "H.264", "HEVC", "AV1 (if supported)" }; CbCodec.SelectedIndex = 0;
        Diagnostics.Added += l => Dispatcher.InvokeAsync(() => { TbLog.AppendText(l + Environment.NewLine); TbLog.ScrollToEnd(); });
        decoder.Log += Diagnostics.Log; decoder.FrameDecoded += OnDecoded; decoder.DecodeMs += ms => session?.ReportDecode(ms);
        decoder.NeedKeyframe += () => session?.RequestKeyframe();
        audioOk = audio.Start(); if (!audioOk) Diagnostics.Log("audio output unavailable");
        uiTimer.Tick += (_, _) => RefreshUi(); uiTimer.Start();
        Loaded += (_, _) => { if (FfmpegDecoder.FindFfmpeg() == null) { ShowBanner("ffmpeg.exe not found — video decoding unavailable. Reinstall AirLink or run tools\\fetch-ffmpeg.ps1.", true); } _ = ConnectAsync(); };
    }

    // ---------- connection ----------
    private async Task ConnectAsync()
    {
        connectCts?.Cancel(); connectCts = new CancellationTokenSource(); var ct = connectCts.Token;
        session?.Dispose(); session = null; haveFrame = false; Video.Source = null; bmp = null; PairPanel.Visibility = Visibility.Visible; QrImage.Source = null; PairCountdown.Text = "";
        SetStatus("Looking for Phone B over USB…", Brushes.Orange); PairHint.Text = "Looking for Phone B over USB…";
        IPEndPoint? ep = null; int tries = 0;
        while (ep == null && !ct.IsCancellationRequested)
        {
            ep = await RelayDiscovery.FindAsync();
            if (ep == null)
            {
                PairHint.Text = ++tries < 3 ? "Looking for Phone B over USB…" : "Relay not found. On Phone B: connect USB, turn on USB tethering, join Phone A's hotspot, open AirLink Relay and tap Start.";
                try { await Task.Delay(1500, ct); } catch { return; }
            }
        }
        if (ct.IsCancellationRequested || ep == null) return;
        Diagnostics.Log($"relay found at {ep}"); var s = new ReceiverSession(ep, 120); session = s;
        s.Log += Diagnostics.Log;
        s.PairingReady += p => Dispatcher.InvokeAsync(() => ShowQr(p));
        s.StateChanged += st => Dispatcher.InvokeAsync(() => OnState(st));
        s.ConfigChanged += c => Dispatcher.InvokeAsync(() => OnConfig(c));
        s.VideoFrame += f => decoder.Feed(f);
        s.AudioChunk += (pcm, _) => { if (audioOk) audio.Push(pcm); };
        s.Start();
    }

    private void ShowQr(PairingPayload p)
    {
        var m = QrEncoder.Encode(p.ToUri()); var px = QrEncoder.ToBgra(m, 8, out int n);
        QrImage.Source = BitmapSource.Create(n, n, 96, 96, PixelFormats.Bgra32, null, px, n * 4); expiresEpoch = p.ExpiresEpochSec;
        PairHint.Text = $"Scan with AirLink Sender on Phone A.  Relay hotspot address: {p.Host}";
    }

    private void OnState(LinkState st)
    {
        switch (st)
        {
            case LinkState.WaitingForPhone: SetStatus("Waiting for Phone A — scan the QR code", Brushes.Orange); break;
            case LinkState.Streaming: SetStatus(haveFrame ? "Streaming" : "Phone A connected — starting video…", Brushes.LimeGreen); HideBanner(); break;
            case LinkState.PhoneLost: SetStatus("Phone A stopped sending — waiting to reconnect", Brushes.Orange); ShowBanner("Phone A disconnected — it will reconnect automatically", false); break;
            case LinkState.RelayLost: SetStatus("Lost Phone B (USB) — reconnecting…", Brushes.OrangeRed); ShowBanner("USB relay connection lost — reconnecting…", true); break;
            case LinkState.PairingExpired: SetStatus("QR code expired", Brushes.OrangeRed); PairCountdown.Text = "Expired — click New code"; break;
        }
    }

    private void OnConfig(StreamConfig c)
    {
        bool restart = currentCfg == null || currentCfg.Codec != c.Codec || currentCfg.Width != c.Width || currentCfg.Height != c.Height; currentCfg = c;
        Diagnostics.Log($"stream {c.Width}x{c.Height}@{c.Fps} {c.CodecName} {c.BitrateKbps / 1000} Mbps");
        if (restart) { decoder.HardwareDecode = ChkHw.IsChecked == true; decoder.Start(c); Video.Source = null; bmp = null; FitWindowToAspect(c); }
    }

    private void FitWindowToAspect(StreamConfig c)
    {
        if (WindowState != WindowState.Normal || cleanMode || c.Height == 0) return;
        double a = (double)c.Width / c.Height; double h = Math.Min(ActualHeight, SystemParameters.WorkArea.Height - 40); Width = Math.Max(MinWidth, Math.Min(h * a + (Side.ActualWidth), SystemParameters.WorkArea.Width - 40));
    }

    // ---------- video ----------
    private void OnDecoded(FfmpegDecoder.Frame f)
    {
        var old = Interlocked.Exchange(ref pending, f); if (old != null) ArrayPool<byte>.Shared.Return(old.Buffer);   // latest frame wins: never queue
        if (Interlocked.Exchange(ref renderScheduled, 1) == 0) Dispatcher.InvokeAsync(Render, DispatcherPriority.Render);
    }

    private void Render()
    {
        Interlocked.Exchange(ref renderScheduled, 0); var f = Interlocked.Exchange(ref pending, null); if (f == null) return;
        try
        {
            if (bmp == null || bmp.PixelWidth != f.Width || bmp.PixelHeight != f.Height) { bmp = new WriteableBitmap(f.Width, f.Height, 96, 96, PixelFormats.Bgra32, null); Video.Source = bmp; }
            bmp.WritePixels(new Int32Rect(0, 0, f.Width, f.Height), f.Buffer, f.Width * 4, 0); renderedFrames++;
            if (!haveFrame) { haveFrame = true; PairPanel.Visibility = Visibility.Collapsed; HideBanner(); SetStatus("Streaming", Brushes.LimeGreen); }
        }
        finally { ArrayPool<byte>.Shared.Return(f.Buffer); }
    }

    // ---------- periodic UI ----------
    private void RefreshUi()
    {
        var now = DateTime.UtcNow; renderFps = (int)Math.Round(renderedFrames / Math.Max(0.1, (now - lastRenderTick).TotalSeconds)); renderedFrames = 0; lastRenderTick = now;
        if (PairPanel.Visibility == Visibility.Visible && expiresEpoch > 0 && session?.State == LinkState.WaitingForPhone)
        { long left = expiresEpoch - DateTimeOffset.UtcNow.ToUnixTimeSeconds(); PairCountdown.Text = left > 0 ? $"Code valid for {left / 60}:{left % 60:00}" : "Expired — click New code"; }
        if (OverlayBox.Visibility == Visibility.Visible && session != null)
        {
            var s = session.Snapshot();
            Overlay.Text = new StringBuilder()
                .AppendLine($"{s.Width}x{s.Height}  {s.Codec}  (cfg {s.ConfiguredFps} fps)").AppendLine($"FPS      {s.Fps,6:F1}   render {renderFps}")
                .AppendLine($"Bitrate  {s.BitrateKbps / 1000,6:F1} Mbps").AppendLine($"RTT      {s.RttMs,6:F1} ms   jitter {s.JitterMs:F1} ms")
                .AppendLine($"Loss     {s.LossPercent,6:F1} %    dropped {s.FramesDropped}").AppendLine($"Decode   {s.DecodeMs,6:F1} ms")
                .AppendLine($"Relay    rx {s.RelayRx}  fwd {s.RelayFwd}  rej {s.RelayDrop}").Append($"State    {s.State}").ToString();
        }
        if (Side.Visibility == Visibility.Visible && PanelCol.Width.Value > 0) TbAdapters.Text = "Gateways probed: " + string.Join(", ", RelayDiscovery.CandidateGateways().Select(g => g.ToString()).DefaultIfEmpty("none"));
    }

    private void SetStatus(string t, Brush b) { StatusText.Text = t; StatusDot.Fill = b; }
    private void ShowBanner(string t, bool error) { BannerText.Text = t; BannerBox.Visibility = Visibility.Visible; }
    private void HideBanner() => BannerBox.Visibility = Visibility.Collapsed;

    // ---------- controls ----------
    private void Window_KeyDown(object s, KeyEventArgs e)
    {
        if (e.Key == Key.F11) Fullscreen_Click(s, e); else if (e.Key == Key.F10) Clean_Click(s, e); else if (e.Key == Key.F9) ToggleOverlay_Click(s, e);
        else if (e.Key == Key.Escape && WindowStyle == WindowStyle.None) Fullscreen_Click(s, e);
    }
    private void ToggleOverlay_Click(object s, RoutedEventArgs e) => OverlayBox.Visibility = OverlayBox.Visibility == Visibility.Visible ? Visibility.Collapsed : Visibility.Visible;
    private void Fullscreen_Click(object s, RoutedEventArgs e)
    {
        if (WindowStyle != WindowStyle.None) { prevState = WindowState; prevStyle = WindowStyle; WindowStyle = WindowStyle.None; WindowState = WindowState.Maximized; TopBar.Visibility = Visibility.Collapsed; }
        else { WindowStyle = prevStyle; WindowState = prevState; TopBar.Visibility = cleanMode ? Visibility.Collapsed : Visibility.Visible; }
    }
    private void Clean_Click(object s, RoutedEventArgs e)
    {   // Hides every control; the client area is then only the video, ideal for OBS Window Capture.
        cleanMode = !cleanMode; TopBar.Visibility = cleanMode ? Visibility.Collapsed : Visibility.Visible; OverlayBox.Visibility = Visibility.Collapsed; PanelCol.Width = new GridLength(0);
    }
    private void Panel_Click(object s, RoutedEventArgs e) => PanelCol.Width = PanelCol.Width.Value > 0 ? new GridLength(0) : new GridLength(340);
    private void NewCode_Click(object s, RoutedEventArgs e) { currentCfg = null; decoder.Stop(); _ = ConnectAsync(); }
    private void Stop_Click(object s, RoutedEventArgs e) { session?.EndSession(); session = null; decoder.Stop(); haveFrame = false; Video.Source = null; bmp = null; PairPanel.Visibility = Visibility.Visible; QrImage.Source = null; PairHint.Text = "Stopped. Click New code to pair again."; SetStatus("Stopped", Brushes.Gray); }
    private void Mode_Changed(object s, RoutedEventArgs e) { if (ManualBox == null) return; bool manual = RbManual.IsChecked == true; ManualBox.Visibility = manual ? Visibility.Visible : Visibility.Collapsed; if (!manual) session?.SetQualityMode(false); }
    private void Bitrate_Changed(object s, RoutedPropertyChangedEventArgs<double> e) { if (LblBitrate != null) LblBitrate.Text = $"Bitrate: {SlBitrate.Value:F0} Mbps"; }
    private void Apply_Click(object s, RoutedEventArgs e)
    {
        int res = CbRes.SelectedIndex == 0 ? 0 : int.Parse((string)CbRes.SelectedItem); int fps = CbFps.SelectedIndex == 0 ? 0 : int.Parse((string)CbFps.SelectedItem);
        int codec = CbCodec.SelectedIndex; session?.SetQualityMode(true, res, 0, fps, (int)SlBitrate.Value * 1000, codec);
        Diagnostics.Log($"manual quality requested: res {res} fps {fps} {SlBitrate.Value:F0} Mbps codec {CbCodec.SelectedItem}");
    }
    private void Volume_Changed(object s, RoutedPropertyChangedEventArgs<double> e) => audio.SetVolume((float)SlVolume.Value);
    private void Mute_Changed(object s, RoutedEventArgs e) { audio.SetMuted(ChkMute.IsChecked == true); }
    private void Mic_Changed(object s, RoutedEventArgs e) => session?.SetMicEnabled(ChkMic.IsChecked == true);
    private void Sync_Changed(object s, RoutedPropertyChangedEventArgs<double> e) { audio.SyncOffsetMs = (int)SlSync.Value; if (LblSync != null) LblSync.Text = $"Audio delay: {(int)SlSync.Value} ms"; }
    private void Scale_Changed(object s, SelectionChangedEventArgs e)
    {
        if (Video == null) return;
        Video.Stretch = CbScale.SelectedIndex switch { 1 => Stretch.UniformToFill, 2 => Stretch.Fill, 3 => Stretch.None, _ => Stretch.Uniform };
    }
    private void OpenLogs_Click(object s, RoutedEventArgs e) { try { System.Diagnostics.Process.Start("explorer.exe", Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData), "AirLink")); } catch { } }
    private void Window_Closing(object? s, System.ComponentModel.CancelEventArgs e) { connectCts?.Cancel(); session?.EndSession(); decoder.Dispose(); audio.Dispose(); }
}
