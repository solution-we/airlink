using System.Buffers;
using System.Diagnostics;
using AirLink.Core;

namespace AirLink.Receiver;

/// <summary>
/// Low-latency FFmpeg decoder for the encoded access units received by AirLink.
/// The input queue is deliberately small. If decoding falls behind, queued
/// dependent frames are discarded and decoding resumes only at a keyframe.
/// </summary>
public sealed class FfmpegDecoder : IDisposable
{
    public sealed record Frame(byte[] Buffer, int Width, int Height);

    public event Action<Frame>? FrameDecoded;
    public event Action<double>? DecodeMs;
    public event Action? NeedKeyframe;
    public event Action<string>? Log;

    public bool HardwareDecode { get; set; } = true;

    private readonly object queueLock = new();
    private readonly Queue<(byte[] Data, long Timestamp)> queue = new();
    private readonly Queue<long> inflight = new();
    private Process? process;
    private Thread? readerThread;
    private Thread? writerThread;
    private StreamConfig? config;
    private volatile bool running;
    private bool waitingForKeyframe = true;
    private bool usingHardware;
    private int decodedFrames;

    // At 90 FPS, four queued access units are approximately 44 ms.
    private const int MaxQueuedFrames = 4;

    private static readonly byte[] H264Aud = { 0, 0, 0, 1, 0x09, 0xF0 };
    private static readonly byte[] HevcAud = { 0, 0, 0, 1, 0x46, 0x01, 0x50 };

    public static string? FindFfmpeg()
    {
        string local = Path.Combine(AppContext.BaseDirectory, "ffmpeg", "ffmpeg.exe");
        if (File.Exists(local)) return local;

        string executable = OperatingSystem.IsWindows() ? "ffmpeg.exe" : "ffmpeg";
        foreach (string directory in (Environment.GetEnvironmentVariable("PATH") ?? "")
                     .Split(Path.PathSeparator, StringSplitOptions.RemoveEmptyEntries))
        {
            try
            {
                string candidate = Path.Combine(directory.Trim('"'), executable);
                if (File.Exists(candidate)) return candidate;
            }
            catch { }
        }
        return null;
    }

    public bool Start(StreamConfig streamConfig)
    {
        Stop();
        config = streamConfig;

        string? executable = FindFfmpeg();
        if (executable == null)
        {
            Log?.Invoke("ffmpeg.exe not found (expected .\\ffmpeg\\ffmpeg.exe next to AirLink.exe)");
            return false;
        }

        string inputFormat = streamConfig.Codec switch
        {
            Wire.CodecHevc => "hevc",
            Wire.CodecAv1 => "obu",
            _ => "h264"
        };

        usingHardware = HardwareDecode;
        string hardwareArguments = usingHardware ? "-hwaccel auto " : "";
        string arguments =
            "-hide_banner -loglevel warning -nostdin " +
            "-fflags +discardcorrupt+nobuffer -flags low_delay " +
            "-probesize 32 -analyzeduration 0 " +
            hardwareArguments +
            $"-f {inputFormat} -i pipe:0 -an " +
            "-fps_mode passthrough -f rawvideo -pix_fmt bgra pipe:1";

        var startInfo = new ProcessStartInfo(executable, arguments)
        {
            RedirectStandardInput = true,
            RedirectStandardOutput = true,
            RedirectStandardError = true,
            UseShellExecute = false,
            CreateNoWindow = true
        };

        try
        {
            process = Process.Start(startInfo);
            if (process == null)
            {
                Log?.Invoke("FFmpeg process could not be started.");
                return false;
            }
        }
        catch (Exception ex)
        {
            Log?.Invoke("Cannot start FFmpeg: " + ex.Message);
            process = null;
            return false;
        }

        Process activeProcess = process;
        activeProcess.ErrorDataReceived += (_, e) =>
        {
            if (!string.IsNullOrWhiteSpace(e.Data)) Log?.Invoke("FFmpeg: " + e.Data);
        };
        activeProcess.BeginErrorReadLine();

        lock (queueLock)
        {
            queue.Clear();
            inflight.Clear();
            waitingForKeyframe = true;
        }

        decodedFrames = 0;
        running = true;
        int width = streamConfig.Width;
        int height = streamConfig.Height;

        readerThread = new Thread(() => ReadLoop(activeProcess, width, height))
        {
            IsBackground = true,
            Name = "AirLink-FFmpeg-Reader",
            Priority = ThreadPriority.AboveNormal
        };
        writerThread = new Thread(() => WriteLoop(activeProcess))
        {
            IsBackground = true,
            Name = "AirLink-FFmpeg-Writer",
            Priority = ThreadPriority.AboveNormal
        };

        readerThread.Start();
        writerThread.Start();
        Log?.Invoke($"Decoder started: {streamConfig.CodecName} {width}x{height} ({(usingHardware ? "hardware requested" : "software")})");
        return true;
    }

    public void Feed(EncodedFrame frame)
    {
        bool requestKeyframe = false;
        lock (queueLock)
        {
            if (!running) return;
            if (waitingForKeyframe && !frame.Key) return;

            if (frame.Key) waitingForKeyframe = false;

            if (queue.Count >= MaxQueuedFrames)
            {
                // H.264/HEVC P-frames depend on earlier reference frames. Do not
                // drop an arbitrary middle frame and continue decoding the GOP.
                queue.Clear();
                waitingForKeyframe = true;
                if (frame.Key)
                    waitingForKeyframe = false;
                else
                    requestKeyframe = true;
            }

            if (!waitingForKeyframe)
            {
                queue.Enqueue((frame.Data, Stopwatch.GetTimestamp()));
                Monitor.Pulse(queueLock);
            }
        }

        if (requestKeyframe)
        {
            Log?.Invoke("Decoder input queue overloaded; discarded queued GOP data and requested a keyframe.");
            NeedKeyframe?.Invoke();
        }
    }

    private void WriteLoop(Process activeProcess)
    {
        try
        {
            Stream input = activeProcess.StandardInput.BaseStream;
            while (running && !activeProcess.HasExited)
            {
                (byte[] Data, long Timestamp) item;
                lock (queueLock)
                {
                    while (queue.Count == 0 && running)
                        Monitor.Wait(queueLock, 100);
                    if (!running) return;
                    if (queue.Count == 0) continue;
                    item = queue.Dequeue();
                    inflight.Enqueue(item.Timestamp);
                }

                input.Write(item.Data, 0, item.Data.Length);
                byte[]? aud = config?.Codec switch
                {
                    Wire.CodecH264 => H264Aud,
                    Wire.CodecHevc => HevcAud,
                    _ => null
                };
                if (aud != null) input.Write(aud, 0, aud.Length);
            }
        }
        catch (Exception ex)
        {
            if (running) Log?.Invoke("FFmpeg input pipe failed: " + ex.Message);
        }
    }

    private void ReadLoop(Process activeProcess, int width, int height)
    {
        int frameBytes;
        try { frameBytes = checked(width * height * 4); }
        catch (OverflowException)
        {
            Log?.Invoke("Invalid video dimensions; decoded frame size overflowed.");
            return;
        }

        var startup = Stopwatch.StartNew();
        try
        {
            Stream output = activeProcess.StandardOutput.BaseStream;
            while (running && !activeProcess.HasExited)
            {
                byte[] buffer = ArrayPool<byte>.Shared.Rent(frameBytes);
                try
                {
                    output.ReadExactly(buffer, 0, frameBytes);
                }
                catch
                {
                    ArrayPool<byte>.Shared.Return(buffer);
                    break;
                }

                long timestamp = 0;
                lock (queueLock)
                {
                    if (inflight.Count > 0) timestamp = inflight.Dequeue();
                }

                if (timestamp != 0)
                    DecodeMs?.Invoke((Stopwatch.GetTimestamp() - timestamp) * 1000.0 / Stopwatch.Frequency);

                Interlocked.Increment(ref decodedFrames);
                var handler = FrameDecoded;
                if (handler == null)
                {
                    ArrayPool<byte>.Shared.Return(buffer);
                    continue;
                }

                try { handler(new Frame(buffer, width, height)); }
                catch
                {
                    // A subscriber owns the buffer only after its callback succeeds.
                    ArrayPool<byte>.Shared.Return(buffer);
                    throw;
                }
            }
        }
        catch (Exception ex)
        {
            if (running) Log?.Invoke("FFmpeg output pipe failed: " + ex.Message);
        }

        if (running && Volatile.Read(ref decodedFrames) == 0 && usingHardware && startup.ElapsedMilliseconds < 5000)
        {
            Log?.Invoke("Hardware decoding produced no frames; retrying with software decoding.");
            HardwareDecode = false;
            StreamConfig? retryConfig = config;
            if (retryConfig != null)
            {
                ThreadPool.QueueUserWorkItem(_ =>
                {
                    if (Start(retryConfig)) NeedKeyframe?.Invoke();
                });
            }
        }
    }

    public void Stop()
    {
        running = false;
        lock (queueLock)
        {
            queue.Clear();
            inflight.Clear();
            Monitor.PulseAll(queueLock);
        }

        Process? oldProcess = process;
        process = null;
        try { oldProcess?.StandardInput.Close(); } catch { }
        try
        {
            if (oldProcess is { HasExited: false }) oldProcess.Kill(entireProcessTree: true);
        }
        catch { }

        JoinUnlessCurrent(readerThread);
        JoinUnlessCurrent(writerThread);
        readerThread = null;
        writerThread = null;
        try { oldProcess?.Dispose(); } catch { }
    }

    private static void JoinUnlessCurrent(Thread? thread)
    {
        if (thread == null || thread == Thread.CurrentThread) return;
        try { thread.Join(750); } catch { }
    }

    public void Dispose() => Stop();
}
