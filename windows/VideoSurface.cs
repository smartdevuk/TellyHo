using System.ComponentModel;
using System.Diagnostics;
using System.Globalization;
using System.IO;
using System.Runtime.InteropServices;
using System.Windows.Interop;
using System.Windows.Media;
using System.Windows.Threading;

namespace TellyHo;

// Values match libvlc_state_t in VLC 3.
public enum PlaybackState { Idle, Opening, Buffering, Playing, Paused, Stopped, Ended, Error }

public sealed record VideoTrack(int Id, string Name);

public sealed partial class VideoSurface : HwndHost
{
    private const string PlaybackError = "Playback failed. Check the source and connection, then try again.";
    private const string InstallError = "The playback engine couldn’t start. Run the Telly Ho! installer again and choose Repair.";
    private readonly DispatcherTimer refresh = new() { Interval = TimeSpan.FromMilliseconds(300) };
    private readonly DispatcherTimer click = new() { Interval = TimeSpan.FromMilliseconds(GetDoubleClickTime()) };
    private nint window;
    private nint? pointerPosition;
    private Action? pendingPlay;
    private bool disposed;
    private volatile int generation;
    private int volume = 100;
    private bool muted;
    private double speed = 1;
    private int audioTrack = -1;
    private int subtitleTrack = -1;

    // VLC 3 can block in stop. Only this serial worker accesses the native handles.
    private readonly TaskFactory worker = new(new ConcurrentExclusiveSchedulerPair().ExclusiveScheduler);
    private nint instance;
    private nint player;
    private readonly Vlc.EventCallback onEvent;
    private volatile bool failed;
    private volatile bool buffering;

    public VideoSurface()
    {
        onEvent = HandlePlayerEvent;
        refresh.Tick += (_, _) => Poll();
        click.Tick += (_, _) =>
        {
            click.Stop();
            Clicked?.Invoke(this, EventArgs.Empty);
        };
    }

    public event EventHandler? Clicked;
    public event EventHandler? DoubleClicked;
    public event Action<int>? Wheeled;
    public event Action? PointerMoved;
    public event Action? DragRequested;
    public event Action? MenuRequested;
    public event EventHandler? Updated;

    public PlaybackState State { get; private set; }
    public string? ErrorMessage { get; private set; }
    public long PositionMs { get; private set; }
    public long DurationMs { get; private set; }
    public bool CanSeek { get; private set; }
    public IReadOnlyList<VideoTrack> AudioTracks { get; private set; } = [];
    public IReadOnlyList<VideoTrack> SubtitleTracks { get; private set; } = [];

    public int Volume
    {
        get => volume;
        set
        {
            volume = Math.Clamp(value, 0, 100);
            int level = volume;
            Control(handle => Vlc.libvlc_audio_set_volume(handle, level));
        }
    }

    public bool Muted
    {
        get => muted;
        set
        {
            muted = value;
            Control(handle => Vlc.libvlc_audio_set_mute(handle, value ? 1 : 0));
        }
    }

    public double Speed
    {
        get => speed;
        set
        {
            speed = double.IsFinite(value) ? Math.Clamp(value, 0.25, 4) : 1;
            float rate = (float)speed;
            Control(handle => Vlc.libvlc_media_player_set_rate(handle, rate));
        }
    }

    public int AudioTrack
    {
        get => audioTrack;
        set => Control(handle => Vlc.libvlc_audio_set_track(handle, value));
    }

    public int SubtitleTrack
    {
        get => subtitleTrack;
        set => Control(handle => Vlc.libvlc_video_set_spu(handle, value));
    }

    public void Play(string url, long startMs = 0, string? userAgent = null, string? recording = null) =>
        BeginPlayback(url, startMs, userAgent, recording, savedRecording: false);

    internal void PlaySavedRecording(string path, long startMs = 0) =>
        BeginPlayback(path, startMs, null, null, savedRecording: true);

    private void BeginPlayback(string url, long startMs, string? userAgent, string? recording, bool savedRecording)
    {
        VerifyAccess();
        ObjectDisposedException.ThrowIf(disposed, this);
        Reset(PlaybackState.Opening);
        PositionMs = Math.Max(0, startMs);
        pendingPlay = () => Open(url, startMs, userAgent, recording, savedRecording);
        if (window != 0)
        {
            StartPending();
        }
        Updated?.Invoke(this, EventArgs.Empty);
    }

    private void StartPending()
    {
        var start = pendingPlay;
        pendingPlay = null;
        start?.Invoke();
    }

    private void Open(string url, long startMs, string? userAgent, string? recording, bool savedRecording)
    {
        int request = generation;
        nint target = window;
        int level = volume;
        bool silent = muted;
        float rate = (float)speed;
        _ = worker.StartNew(() =>
        {
            if (request != generation)
            {
                return;
            }

            string? error;
            try
            {
                ReleasePlayer();
                if (request != generation)
                {
                    return;
                }
                error = StartPlayer(target, url, startMs, userAgent, level, silent, rate, recording, savedRecording, request);
            }
            catch (Exception ex) when (ex is TypeInitializationException or DllNotFoundException
                or BadImageFormatException or EntryPointNotFoundException)
            {
                error = InstallError;
            }
            catch (Exception ex) when (savedRecording && ex is IOException or UnauthorizedAccessException
                or ArgumentException or NotSupportedException)
            {
                error = RecordingUnavailable;
            }
            if (error != null)
            {
                ReleasePlayer();
                Dispatcher.InvokeAsync(() =>
                {
                    if (request == generation)
                    {
                        State = PlaybackState.Error;
                        ErrorMessage = error;
                        Updated?.Invoke(this, EventArgs.Empty);
                    }
                });
            }
        });
        refresh.Start();
    }

    private string? StartPlayer(nint target, string url, long startMs, string? userAgent,
        int level, bool silent, float rate, string? recording, bool savedRecording, int request)
    {
        Uri? uri = null;
        if (!savedRecording && (!Uri.TryCreate(url, UriKind.Absolute, out uri) || url.Any(char.IsControl)
            || uri.Scheme is not ("http" or "https" or "file") || uri.UserInfo.Length != 0
            || (uri.IsFile && (uri.Host.Length != 0 || uri.IsUnc || !LocalDrivePath(uri.LocalPath)))
            || (recording != null && !LocalDrivePath(recording))))
        {
            return "This video address is invalid or unsupported.";
        }

        if (instance == 0)
        {
            instance = Vlc.Create();
            if (instance == 0)
            {
                return InstallError;
            }
        }
        nint media = savedRecording ? OpenSavedRecording(url, request)
            : recording != null ? OpenRecording(recording, request) : uri!.IsFile
            ? Vlc.libvlc_media_new_path(instance, uri.LocalPath)
            : Vlc.libvlc_media_new_location(instance, uri.AbsoluteUri);
        if (media == 0)
        {
            return savedRecording ? RecordingUnavailable : PlaybackError;
        }
        try
        {
            if (startMs > 0)
            {
                Vlc.libvlc_media_add_option(media, ":start-time=" + (startMs / 1000m).ToString(CultureInfo.InvariantCulture));
            }
            if (recording != null || savedRecording)
            {
                Vlc.libvlc_media_add_option(media, ":demux=ts");
                if (savedRecording) Vlc.libvlc_media_add_option(media, ":no-sub-autodetect-file");
            }
            else if (!uri!.IsFile)
            {
                var agent = string.IsNullOrWhiteSpace(userAgent) ? "TellyHo/1.0 Windows" : userAgent.Trim();
                if (agent.Length > 256 || agent.Any(c => c is < ' ' or > '~'))
                {
                    return "The source user agent is invalid.";
                }
                Vlc.libvlc_media_add_option(media, ":http-user-agent=" + agent);
            }
            player = Vlc.libvlc_media_player_new_from_media(media);
        }
        finally
        {
            Vlc.libvlc_media_release(media);
        }
        if (player == 0)
        {
            return PlaybackError;
        }

        failed = buffering = false;
        var events = Vlc.libvlc_media_player_event_manager(player);
        if (Vlc.libvlc_event_attach(events, Vlc.Error, onEvent, 0) != 0
            || Vlc.libvlc_event_attach(events, Vlc.Buffering, onEvent, 0) != 0)
        {
            return PlaybackError;
        }
        Vlc.libvlc_media_player_set_hwnd(player, target);
        // Both must be off for VLC to pass mouse messages through its video child.
        Vlc.libvlc_video_set_mouse_input(player, 0);
        Vlc.libvlc_video_set_key_input(player, 0);
        Vlc.libvlc_audio_set_volume(player, level);
        Vlc.libvlc_audio_set_mute(player, silent ? 1 : 0);
        Vlc.libvlc_media_player_set_rate(player, rate);
        return Vlc.libvlc_media_player_play(player) == 0 ? null : PlaybackError;
    }

    // The native error state can change to Ended before the next poll.
    private void HandlePlayerEvent(in Vlc.PlayerEvent notification, nint userData)
    {
        if (notification.Type == Vlc.Error)
        {
            failed = true;
        }
        else if (notification.Type == Vlc.Buffering)
        {
            buffering = notification.Cache < 100;
        }
    }

    private void Poll()
    {
        refresh.Stop();
        int request = generation;
        int previousAudio = audioTrack;
        int level = volume;
        bool silent = muted;
        _ = worker.StartNew(() =>
        {
            if (request != generation || player == 0)
            {
                return;
            }
            var state = Vlc.libvlc_media_player_get_state(player);
            if (failed)
            {
                state = PlaybackState.Error;
            }
            else if (state == PlaybackState.Idle)
            {
                state = PlaybackState.Opening;
            }
            else if (state == PlaybackState.Playing && buffering)
            {
                state = PlaybackState.Buffering;
            }
            bool finished = state is PlaybackState.Ended or PlaybackState.Error or PlaybackState.Stopped;
            long position = Vlc.libvlc_media_player_get_time(player);
            long duration = Vlc.libvlc_media_player_get_length(player);
            bool seekable = !finished && Vlc.libvlc_media_player_is_seekable(player) != 0;
            var audio = Vlc.ReadTracks(Vlc.libvlc_audio_get_track_description(player));
            var subtitles = Vlc.ReadTracks(Vlc.libvlc_video_get_spu_description(player));
            int selectedAudio = Vlc.libvlc_audio_get_track(player);
            int selectedSubtitle = Vlc.libvlc_video_get_spu(player);
            if (!finished && selectedAudio >= 0 && selectedAudio != previousAudio)
            {
                // Some outputs are only created once VLC has selected an audio stream.
                Vlc.libvlc_audio_set_volume(player, level);
                Vlc.libvlc_audio_set_mute(player, silent ? 1 : 0);
            }
            if (finished)
            {
                ReleasePlayer();
            }
            Dispatcher.InvokeAsync(() =>
            {
                if (request != generation)
                {
                    return;
                }
                State = state;
                ErrorMessage = state == PlaybackState.Error ? PlaybackError : null;
                if (duration > 0)
                {
                    DurationMs = duration;
                }
                if (state == PlaybackState.Ended && DurationMs > 0)
                {
                    PositionMs = DurationMs;
                }
                else if (position >= 0 && state is PlaybackState.Playing or PlaybackState.Paused)
                {
                    PositionMs = position;
                }
                CanSeek = seekable;
                audioTrack = selectedAudio;
                subtitleTrack = selectedSubtitle;
                if (!AudioTracks.SequenceEqual(audio)) AudioTracks = audio;
                if (!SubtitleTracks.SequenceEqual(subtitles)) SubtitleTracks = subtitles;
                if (!finished)
                {
                    refresh.Start();
                }
                Updated?.Invoke(this, EventArgs.Empty);
            });
        });
    }

    private void Control(Action<nint> action)
    {
        int request = generation;
        _ = worker.StartNew(() =>
        {
            if (request == generation && player != 0)
            {
                action(player);
            }
        });
    }

    public void TogglePause() => Control(handle => Vlc.libvlc_media_player_pause(handle));

    public void Seek(long positionMs) => Control(handle =>
    {
        if (Vlc.libvlc_media_player_is_seekable(handle) != 0)
        {
            long duration = Vlc.libvlc_media_player_get_length(handle);
            Vlc.libvlc_media_player_set_time(handle, Math.Clamp(positionMs, 0, duration > 0 ? duration : long.MaxValue));
        }
    });

    public Task<bool> SnapshotAsync(string path)
    {
        int request = generation;
        return worker.StartNew(() =>
        {
            if (request != generation || player == 0 || !Path.IsPathFullyQualified(path)
                || File.Exists(path) || Directory.Exists(path))
            {
                return false;
            }
            try
            {
                Directory.CreateDirectory(Path.GetDirectoryName(path)!);
                return Vlc.libvlc_video_take_snapshot(player, 0, path, 0, 0) == 0 && new FileInfo(path).Length > 0;
            }
            catch (Exception ex) when (ex is IOException or UnauthorizedAccessException or ArgumentException)
            {
                return false;
            }
        });
    }

    public void Stop() => _ = StopAsync();

    public Task StopAsync()
    {
        VerifyAccess();
        Reset(PlaybackState.Stopped);
        var stopping = worker.StartNew(Release);
        Updated?.Invoke(this, EventArgs.Empty);
        return stopping;
    }

    private void Reset(PlaybackState state)
    {
        generation++;
        refresh.Stop();
        click.Stop();
        pendingPlay = null;
        State = state;
        ErrorMessage = null;
        PositionMs = DurationMs = 0;
        CanSeek = false;
        audioTrack = subtitleTrack = -1;
        AudioTracks = SubtitleTracks = [];
    }

    private void ReleasePlayer()
    {
        recordingReader?.Stop();
        if (player != 0)
        {
            Vlc.libvlc_media_player_stop(player);
            Vlc.libvlc_media_player_release(player);
            player = 0;
            GC.KeepAlive(onEvent);
        }
        recordingReader?.Dispose();
        recordingReader = null;
        CloseSavedRecording();
    }

    private void Release()
    {
        ReleasePlayer();
        if (instance != 0)
        {
            Vlc.libvlc_release(instance);
            instance = 0;
        }
    }

    protected override void Dispose(bool disposing)
    {
        if (disposing && !disposed)
        {
            disposed = true;
            Reset(PlaybackState.Stopped);
            _ = worker.StartNew(Release);
        }
        base.Dispose(disposing);
    }

    protected override HandleRef BuildWindowCore(HandleRef hwndParent)
    {
        const uint child = 0x40000000, visible = 0x10000000, clipChildren = 0x02000000, clipSiblings = 0x04000000;
        const uint blackRectangle = 0x04, notify = 0x100;
        window = CreateWindowExW(0, "STATIC", "", child | visible | clipChildren | clipSiblings | blackRectangle | notify,
            0, 0, 1, 1, hwndParent.Handle, 0, 0, 0);
        if (window == 0)
        {
            throw new Win32Exception(Marshal.GetLastWin32Error());
        }
        StartPending();
        return new HandleRef(this, window);
    }

    protected override void DestroyWindowCore(HandleRef hwnd)
    {
        visibleArea = default;
        window = 0;
        DestroyWindow(hwnd.Handle);
    }

    // HwndHost sits above WPF. Reveal the controls underneath without resizing VLC's picture.
    private (int Width, int Height) visibleArea;
    internal void CoverBottom(double inset)
    {
        if (window == 0) return;
        var scale = VisualTreeHelper.GetDpi(this);
        (int Width, int Height) area = inset <= 0 ? default :
            ((int)Math.Round(ActualWidth * scale.DpiScaleX), (int)Math.Round((ActualHeight - inset) * scale.DpiScaleY));
        if (visibleArea == area) return;
        nint region = 0;
        if (area != default)
        {
            region = CreateRectRgn(0, 0, area.Width, Math.Max(0, area.Height));
            if (region == 0) return;
        }
        // Windows takes ownership of the region only on success.
        if (SetWindowRgn(window, region, true) != 0) visibleArea = area;
        else if (region != 0) DeleteObject(region);
    }

    protected override nint WndProc(nint hwnd, int msg, nint wParam, nint lParam, ref bool handled)
    {
        const int leftDown = 0x201, leftDoubleClick = 0x203, mouseWheel = 0x20A;
        switch (msg)
        {
            case 0x200: // WM_MOUSEMOVE
                // Changing the visible region can generate a move for a stationary cursor.
                if (pointerPosition != lParam)
                {
                    pointerPosition = lParam;
                    PointerMoved?.Invoke();
                }
                break;
            case 0x205: // WM_RBUTTONUP
                MenuRequested?.Invoke();
                break;
            case leftDown:
                if (DragRequested != null && GetCursorPos(out var origin) && DragDetect(hwnd, origin))
                {
                    click.Stop();
                    DragRequested?.Invoke();
                    break;
                }
                click.Start();
                break;
            case leftDoubleClick:
                click.Stop();
                DoubleClicked?.Invoke(this, EventArgs.Empty);
                break;
            case mouseWheel:
                Wheeled?.Invoke((short)(wParam >> 16));
                break;
            default:
                return base.WndProc(hwnd, msg, wParam, lParam, ref handled);
        }
        handled = true;
        return 0;
    }

    [DllImport("user32.dll", CharSet = CharSet.Unicode, SetLastError = true, ExactSpelling = true)]
    private static extern nint CreateWindowExW(uint exStyle, string className, string title, uint style,
        int x, int y, int width, int height, nint parent, nint menu, nint instance, nint creationData);

    [DllImport("user32.dll")] private static extern bool DestroyWindow(nint hwnd);
    [DllImport("user32.dll")] private static extern uint GetDoubleClickTime();
    [StructLayout(LayoutKind.Sequential)]
    private struct ScreenPoint { public int X, Y; }
    [DllImport("user32.dll")] private static extern bool GetCursorPos(out ScreenPoint point);
    [DllImport("user32.dll")] private static extern bool DragDetect(nint hwnd, ScreenPoint point);
    [DllImport("user32.dll")] private static extern int SetWindowRgn(nint hwnd, nint region, bool redraw);
    [DllImport("gdi32.dll")] private static extern nint CreateRectRgn(int left, int top, int right, int bottom);
    [DllImport("gdi32.dll")] private static extern bool DeleteObject(nint obj);

    internal static bool VlcInstalled
    {
        get
        {
            try { return FindVlc() != null; }
            catch (Exception e) when (e is IOException or UnauthorizedAccessException or Win32Exception) { return false; }
        }
    }

    private static string? FindVlc()
    {
        string directory = Path.Combine(AppContext.BaseDirectory, "vlc");
        string path = Path.Combine(directory, "libvlc.dll");
        if (RuntimeInformation.ProcessArchitecture != Architecture.X64 || !Path.IsPathFullyQualified(directory)
            || !File.Exists(path) || FileVersionInfo.GetVersionInfo(path).FileMajorPart != 3
            || !File.Exists(Path.Combine(directory, "libvlccore.dll"))
            || !File.Exists(Path.Combine(directory, "plugins", "codec", "libavcodec_plugin.dll"))
            || !File.Exists(Path.Combine(directory, "plugins", "demux", "libmp4_plugin.dll")))
            return null;
        return path;
    }

    private static class Vlc
    {
        private const string Library = "TellyHo.LibVLC";
        internal const int Buffering = 0x103, Error = 0x10A;

        static Vlc()
        {
            string path = FindVlc() ?? throw new DllNotFoundException();
            // Isolate our private runtime from plugin directories inherited from other VLC installations.
            Environment.SetEnvironmentVariable("VLC_PLUGIN_PATH", null, EnvironmentVariableTarget.Process);
            Environment.SetEnvironmentVariable("VLC_DATA_PATH", null, EnvironmentVariableTarget.Process);
            var module = NativeLibrary.Load(path, typeof(Vlc).Assembly,
                DllImportSearchPath.UseDllDirectoryForDependencies | DllImportSearchPath.System32);
            NativeLibrary.SetDllImportResolver(typeof(Vlc).Assembly, (name, _, _) => name == Library ? module : 0);
        }

        internal static nint Create(bool recording = false)
        {
            string[] arguments = ["--ignore-config", "--quiet", "--no-osd", "--no-video-title-show",
                "--no-snapshot-preview", "--no-metadata-network-access", "--sub-language=none"];
            if (recording)
                arguments = [.. arguments, "--no-interact", "--no-playlist-autostart", "--no-auto-preparse",
                    "--no-sub-autodetect-file", "--no-sout-display", "--no-sout-keep"];
            return libvlc_new(arguments.Length, arguments);
        }

        [UnmanagedFunctionPointer(CallingConvention.Cdecl)]
        internal delegate void EventCallback(in PlayerEvent notification, nint userData);

        [StructLayout(LayoutKind.Sequential)]
        internal readonly struct PlayerEvent
        {
            internal readonly int Type;
            internal readonly nint Sender;
            internal readonly float Cache;
        }

        [StructLayout(LayoutKind.Sequential)]
        private readonly struct Track
        {
            internal readonly int Id;
            internal readonly nint Name;
            internal readonly nint Next;
        }

        internal static IReadOnlyList<VideoTrack> ReadTracks(nint head)
        {
            if (head == 0)
            {
                return [];
            }
            try
            {
                var tracks = new List<VideoTrack>();
                nint current = head;
                while (current != 0)
                {
                    var track = Marshal.PtrToStructure<Track>(current);
                    if (track.Id >= 0)
                    {
                        tracks.Add(new VideoTrack(track.Id, Marshal.PtrToStringUTF8(track.Name) ?? $"Track {track.Id}"));
                    }
                    current = track.Next;
                }
                return tracks;
            }
            finally
            {
                libvlc_track_description_list_release(head);
            }
        }

        [DllImport(Library)]
        private static extern nint libvlc_new(int count,
            [MarshalAs(UnmanagedType.LPArray, ArraySubType = UnmanagedType.LPStr)] string[] arguments);
        [DllImport(Library)] internal static extern void libvlc_release(nint instance);
        [DllImport(Library)] internal static extern nint libvlc_media_new_location(nint instance, [MarshalAs(UnmanagedType.LPUTF8Str)] string url);
        [DllImport(Library)] internal static extern nint libvlc_media_new_path(nint instance, [MarshalAs(UnmanagedType.LPUTF8Str)] string path);
        [DllImport(Library)] internal static extern void libvlc_media_add_option(nint media, [MarshalAs(UnmanagedType.LPUTF8Str)] string option);
        [DllImport(Library)] internal static extern void libvlc_media_release(nint media);
        [DllImport(Library)] internal static extern nint libvlc_media_player_new_from_media(nint media);
        [DllImport(Library)] internal static extern void libvlc_media_player_release(nint player);
        [DllImport(Library)] internal static extern nint libvlc_media_player_event_manager(nint player);
        [DllImport(Library)] internal static extern int libvlc_event_attach(nint events, int type, EventCallback callback, nint userData);
        [DllImport(Library)] internal static extern void libvlc_media_player_set_hwnd(nint player, nint window);
        [DllImport(Library)] internal static extern void libvlc_video_set_mouse_input(nint player, uint enabled);
        [DllImport(Library)] internal static extern void libvlc_video_set_key_input(nint player, uint enabled);
        [DllImport(Library)] internal static extern int libvlc_media_player_play(nint player);
        [DllImport(Library)] internal static extern void libvlc_media_player_stop(nint player);
        [DllImport(Library)] internal static extern void libvlc_media_player_pause(nint player);
        [DllImport(Library)] internal static extern PlaybackState libvlc_media_player_get_state(nint player);
        [DllImport(Library)] internal static extern long libvlc_media_player_get_time(nint player);
        [DllImport(Library)] internal static extern long libvlc_media_player_get_length(nint player);
        [DllImport(Library)] internal static extern int libvlc_media_player_is_seekable(nint player);
        [DllImport(Library)] internal static extern void libvlc_media_player_set_time(nint player, long position);
        [DllImport(Library)] internal static extern int libvlc_media_player_set_rate(nint player, float rate);
        [DllImport(Library)] internal static extern int libvlc_audio_set_volume(nint player, int volume);
        [DllImport(Library)] internal static extern void libvlc_audio_set_mute(nint player, int muted);
        [DllImport(Library)] internal static extern int libvlc_audio_get_track(nint player);
        [DllImport(Library)] internal static extern int libvlc_audio_set_track(nint player, int id);
        [DllImport(Library)] internal static extern nint libvlc_audio_get_track_description(nint player);
        [DllImport(Library)] internal static extern int libvlc_video_get_spu(nint player);
        [DllImport(Library)] internal static extern int libvlc_video_set_spu(nint player, int id);
        [DllImport(Library)] internal static extern nint libvlc_video_get_spu_description(nint player);
        [DllImport(Library)] private static extern void libvlc_track_description_list_release(nint head);
        [DllImport(Library)]
        internal static extern int libvlc_video_take_snapshot(nint player, uint output,
            [MarshalAs(UnmanagedType.LPUTF8Str)] string path, uint width, uint height);
    }
}
