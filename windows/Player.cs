using System.ComponentModel;
using System.IO;
using System.Runtime.InteropServices;
using System.Windows;
using System.Windows.Automation;
using System.Windows.Controls;
using System.Windows.Controls.Primitives;
using System.Windows.Input;
using System.Windows.Interop;
using System.Windows.Media;
using System.Windows.Shell;
using System.Windows.Threading;
using Microsoft.Win32;

namespace TellyHo;

public partial class Shell
{
    const string CompactIcon = "M1,3 H23 V21 H1 Z M3,5 V19 H21 V5 Z M11,11 H19 V17 H11 Z";
    enum DisplayMode { Normal, Full, Mini, Windowed }
    DisplayMode mode;
    MediaItem? current;
    Channel? live;
    bool triedTransport;
    void BindTaskbar()
    {
        void Thumb(string label, string geometry, Action action)
        {
            var group = new DrawingGroup();
            group.Children.Add(new GeometryDrawing(Brushes.Transparent, null, new RectangleGeometry(new Rect(0, 0, 24, 24))));
            group.Children.Add(new GeometryDrawing(Mint, null, Geometry.Parse(geometry)));
            var button = new ThumbButtonInfo { Description = label, ImageSource = new DrawingImage(group) };
            button.Click += (_, _) => action();
            TaskbarItemInfo!.ThumbButtonInfos.Add(button);
        }
        Thumb("Previous channel", "M3,4 H6 V20 H3 Z M20,4 L8,12 L20,20 Z", PreviousChannel);
        Thumb("Play / pause", "M2,4 L12,12 L2,20 Z M14,5 H17 V19 H14 Z M19,5 H22 V19 H19 Z", TogglePause);
        Thumb("Toggle compact mode (P)", CompactIcon, ToggleMini);
    }
    readonly Slider videoVolume = new() { Minimum = 0, Maximum = 100, IsMoveToPointEnabled = true, Width = 78, VerticalAlignment = VerticalAlignment.Center };
    Button pause = null!, speaker = null!, more = null!, screen = null!, mini = null!, stop = null!;
    Rect regular, movieWindow = Rect.Empty;
    bool maximised, movieMaximised, nativeStopped, keyboardControls, menuOpen;
    bool draggingSeek, updatingSeek;
    long? seekTarget;
    long seekUntil;
    int lastPosition;
    DateTime controlsUntil, messageUntil;
    PlaybackState lastState;
    WindowChrome? chrome;
    [DllImport("user32.dll")] static extern IntPtr MonitorFromWindow(IntPtr window, int flags);
    [StructLayout(LayoutKind.Sequential)]
    struct MonitorData
    {
        public int size, left, top, right, bottom, workLeft, workTop, workRight, workBottom, flags;
    }
    [DllImport("user32.dll", CharSet = CharSet.Unicode)] static extern bool GetMonitorInfo(IntPtr monitor, ref MonitorData info);
    [DllImport("kernel32.dll")] static extern uint SetThreadExecutionState(uint flags);
    const uint Continuous = 0x80000000;
    void BindPlayer()
    {
        chrome = WindowChrome.GetWindowChrome(this);
        Button ControlButton(StackPanel panel, string glyph, string title, Action action)
        {
            var b = ButtonFor(glyph, action, "Glyph", title);
            b.Padding = new Thickness(7, 5, 7, 5);
            b.Margin = default;
            b.FontSize = 15;
            AutomationProperties.SetName(b, title);
            panel.Children.Add(b);
            return b;
        }
        pause = ControlButton(LeftControls, "\uE769", "Pause or play (Space)", TogglePause);
        speaker = ControlButton(LeftControls, "\uE767", "Mute (M)", Mute);
        LeftControls.Children.Add(videoVolume);
        videoVolume.Visibility = Visibility.Collapsed;
        videoVolume.ValueChanged += (_, _) => { Video.Volume = (int)videoVolume.Value; prefs.Volume = Video.Volume; };
        more = ControlButton(RightControls, "\uE712", "Playback options", () => PlayerMenu());
        mini = ControlButton(RightControls, "", "Compact mode (P)", ToggleMini);
        mini.Content = new System.Windows.Shapes.Path
        {
            Data = Geometry.Parse(CompactIcon), Width = 17, Height = 14, Stretch = Stretch.Fill, Fill = White
        };
        screen = ControlButton(RightControls, "\uE740", "Full screen (F)", ToggleFull);
        stop = ControlButton(RightControls, "\uE8BB", "Stop (S)", StopPlayback);
        BackToLibrary.Click += (_, _) => StopPlayback();
        BindCompact();
        Transport.PreviewMouseDown += (_, _) => keyboardControls = false;
        Transport.MouseEnter += (_, _) => RevealControls();
        Video.Clicked += (_, _) =>
        {
            if (mode is DisplayMode.Normal or DisplayMode.Windowed) TogglePause();
            else
            {
                if (IsActive) Player.Focus();
                RevealControls();
            }
        };
        Video.DoubleClicked += (_, _) => ToggleFull();
        Video.Wheeled += d => VolumeChange(d > 0 ? 5 : -5);
        Video.PointerMoved += () => { if (mode != DisplayMode.Normal) RevealControls(); };
        Video.MenuRequested += () => PlayerMenu(true);
        Video.Updated += (_, _) => UpdateVideo();
        BindSeek();
        Hero.LayoutUpdated += (_, _) => AlignPlayer();
        Drop += (_, e) =>
        {
            if (e.Data.GetData(DataFormats.FileDrop) is string[] { Length: > 0 } files) OpenFile(files[0]);
        };
        Closing += ShutdownPlayer;
    }

    bool CanScrub => current != null && live == null && Video.CanSeek && Video.DurationMs > 0;

    void BindSeek()
    {
        // Own the entire gesture. Slider's move-to-point handler consumes clicks on the track.
        Seek.PreviewMouseLeftButtonDown += (_, e) =>
        {
            if (!CanScrub) return;
            e.Handled = true;
            Seek.Focus();
            if (!Seek.CaptureMouse()) return;
            draggingSeek = true;
            PreviewSeek(TimeAt(e.GetPosition(Seek).X));
        };
        Seek.PreviewMouseMove += (_, e) =>
        {
            if (!CanScrub) return;
            long time = TimeAt(e.GetPosition(Seek).X);
            if (draggingSeek) PreviewSeek(time);
            else Seek.ToolTip = Stamp(time);
        };
        Seek.PreviewMouseLeftButtonUp += (_, e) =>
        {
            if (!draggingSeek) return;
            e.Handled = true;
            draggingSeek = false;
            SeekAt(e.GetPosition(Seek).X);
            Seek.ReleaseMouseCapture();
        };
        Seek.LostMouseCapture += (_, _) => draggingSeek = false;
        Seek.ValueChanged += (_, _) =>
        {
            // Native slider keyboard commands and assistive technology set the value directly.
            if (!updatingSeek && !draggingSeek) SeekTo((long)Seek.Value);
        };
    }

    long TimeAt(double x)
    {
        var track = (Track)Seek.Template.FindName("PART_Track", Seek);
        double thumb = track.Thumb.ActualWidth;
        double fraction = Math.Clamp((x - thumb / 2) / Math.Max(1, Seek.ActualWidth - thumb), 0, 1);
        return (long)(Video.DurationMs * fraction);
    }

    void SetSeekValue(long time)
    {
        updatingSeek = true;
        Seek.Maximum = Video.DurationMs;
        Seek.Value = time;
        updatingSeek = false;
    }

    void PreviewSeek(long time)
    {
        SetSeekValue(time);
        PlayingText.Text = $"{Stamp(time)} / {Stamp(Video.DurationMs)}    {current?.Title}";
        Seek.ToolTip = Stamp(time);
        RevealControls();
    }

    void SeekAt(double x) => SeekTo(TimeAt(x));

    void SeekTo(long time)
    {
        if (!CanScrub) return;
        time = Math.Clamp(time, 0, Video.DurationMs);
        seekTarget = time;
        seekUntil = Environment.TickCount64 + 3000;
        PreviewSeek(time);
        Video.Seek(time);
    }

    void ResetSeek()
    {
        draggingSeek = false;
        seekTarget = null;
        if (Seek.IsMouseCaptured) Seek.ReleaseMouseCapture();
    }

    void OpenFile(string? path = null)
    {
        if (path == null)
        {
            var picker = new OpenFileDialog { Filter = "Videos|*.mp4;*.mkv;*.avi;*.webm;*.ts;*.mov;*.m4v;*.mpg;*.m2ts", Title = "Play a local video" };
            if (picker.ShowDialog(this) != true) return;
            path = picker.FileName;
        }
        if (!new[] { ".mp4", ".mkv", ".avi", ".webm", ".ts", ".mov", ".m4v", ".mpg", ".m2ts" }.Contains(Path.GetExtension(path), StringComparer.OrdinalIgnoreCase)
            || !Path.IsPathFullyQualified(path) || path.StartsWith(@"\\") || !File.Exists(path))
        { Toast("Choose a local video file."); return; }
        PlayMedia(new MediaItem { Kind = "file", Id = "local:" + path, Title = Path.GetFileNameWithoutExtension(path), Url = path });
    }
    bool IsLive(Channel c) => live?.Id == c.Id && Video.State is PlaybackState.Playing or PlaybackState.Paused or PlaybackState.Buffering;
    void PlayChannel(Channel c)
    {
        if (IsLive(c)) { Display(DisplayMode.Full); return; }
        if (view != "Guide") Navigate("Guide");
        else if (mode == DisplayMode.Windowed) Display(DisplayMode.Normal);
        Play(new MediaItem { Id = c.Id, Title = c.Name, Url = c.Url, SourceId = c.SourceId, Kind = "live" }, c);
    }
    void PlayMedia(MediaItem item) => Play(item, null);
    void Play(MediaItem item, Channel? channel)
    {
        string url = item.Url;
        if (item.SourceId != "" && !ProviderHttp.IsWebUrl(url))
        { Toast("This title has no playable link."); return; }
        bool monitor = activeRecording != null && channel?.Id == activeRecording.ChannelId;
        if (!monitor && activeRecording != null && item.SourceId != "" && SourceFor(item.SourceId)?.Kind != "Plex")
        { Toast("This IPTV connection is recording. Stop it in Offline before switching channels."); return; }
        if (!monitor && DownloadingIptv && item.SourceId != "" && SourceFor(item.SourceId)?.Kind != "Plex")
        { Toast("Finish or cancel the offline download before opening a stream."); return; }
        SaveProgress();
        ResetSeek();
        current = item;
        live = channel;
        triedTransport = false;
        if (live != null)
        {
            if (!visible.Contains(live)) { prefs.ReplayOnly = false; SelectGroup(""); }
            Guide.SelectChannel(live.Id);
        }
        Guide.PlayingId = live?.Id;
        var start = live == null ? prefs.History.Find(h => h.Item.Id == item.Id)?.Position ?? 0 : 0;
        Video.Speed = 1;
        Video.Muted = App.Smoke || Video.Muted;
        lastState = PlaybackState.Idle;
        lastPosition = 0;
        messageUntil = DateTime.MinValue;
        Player.Visibility = Visibility.Visible;
        if (channel == null && mode != DisplayMode.Mini) Display(DisplayMode.Full);
        else AlignPlayer();
        RevealControls();
        if (item.Kind == "recording-file") Video.PlaySavedRecording(url, start);
        else Video.Play(url, start, SourceFor(item.SourceId)?.UserAgent, monitor ? RecordingPath(activeRecording!) : null);
        ShowDetails();
        Title = item.Title + "   •   Telly Ho!";
        if (mode == DisplayMode.Normal && view == "Guide") Guide.Focus();
    }

    void AlignPlayer()
    {
        if (mode != DisplayMode.Normal || current == null || !Cover.IsVisible) return;
        var point = Cover.TranslatePoint(new Point(), Root);
        Player.Width = Math.Max(1, Cover.ActualWidth);
        Player.Height = Math.Max(1, Cover.ActualHeight);
        Player.Margin = new Thickness(point.X, point.Y, 0, 0);
    }
    bool ReturnsToGuide => view == "Guide" && (live != null || current?.Kind == "catchup");
    void ToggleFull() => Display(mode != DisplayMode.Full ? DisplayMode.Full :
        ReturnsToGuide ? DisplayMode.Normal : DisplayMode.Windowed);
    void ToggleMini()
    {
        if (mode != DisplayMode.Mini) Display(DisplayMode.Mini);
        else if (beforeCompact == DisplayMode.Full) Display(DisplayMode.Full);
        else Display(ReturnsToGuide ? DisplayMode.Normal : DisplayMode.Windowed);
    }
    void Display(DisplayMode next)
    {
        if (mode == next || next != DisplayMode.Normal && current == null) return;
        if (Seek.IsMouseCaptured) Seek.ReleaseMouseCapture();
        if (next == DisplayMode.Mini) beforeCompact = mode;
        if (mode == DisplayMode.Normal)
        {
            if (WindowState != WindowState.Minimized) maximised = WindowState == WindowState.Maximized;
            regular = RestoreBounds;
        }
        else if (mode == DisplayMode.Windowed)
        {
            if (WindowState != WindowState.Minimized) movieMaximised = WindowState == WindowState.Maximized;
            movieWindow = RestoreBounds;
        }
        else if (mode == DisplayMode.Mini)
        {
            RememberCompactBounds();
            pendingSave.Stop();
            pendingSave.Start();
        }
        var hwnd = new WindowInteropHelper(this).Handle;
        var info = new MonitorData { size = Marshal.SizeOf<MonitorData>() };
        GetMonitorInfo(MonitorFromWindow(hwnd, 2), ref info);
        var fromPixels = PresentationSource.FromVisual(this)!.CompositionTarget!.TransformFromDevice;
        bool windowed = next == DisplayMode.Windowed;
        bool restoreMaximised = windowed ? movieMaximised : maximised;
        mode = next;
        keyboardControls = false;
        WindowState = WindowState.Normal;
        Topmost = next == DisplayMode.Mini && prefs.CompactPinned;
        Header.Visibility = next == DisplayMode.Normal || windowed ? Visibility.Visible : Visibility.Collapsed;
        Workspace.Visibility = Footer.Visibility = next == DisplayMode.Normal ? Visibility.Visible : Visibility.Collapsed;
        Brand.Visibility = Nav.Visibility = LibraryActions.Visibility = windowed ? Visibility.Collapsed : Visibility.Visible;
        BackToLibrary.Visibility = WindowedTitle.Visibility = windowed ? Visibility.Visible : Visibility.Collapsed;
        BackLabel.Text = view == "Welcome" ? "Setup" : view;
        WindowedTitle.Text = current?.Title ?? "";
        Grid.SetRow(Player, windowed ? 1 : 0);
        Grid.SetRowSpan(Player, windowed ? 1 : 3);
        Player.HorizontalAlignment = next == DisplayMode.Normal ? HorizontalAlignment.Left : HorizontalAlignment.Stretch;
        Player.VerticalAlignment = next == DisplayMode.Normal ? VerticalAlignment.Top : VerticalAlignment.Stretch;
        WindowStyle = next == DisplayMode.Full ? WindowStyle.None : WindowStyle.SingleBorderWindow;
        WindowChrome.SetWindowChrome(this, next == DisplayMode.Full ? null : chrome);
        ResizeMode = next == DisplayMode.Full ? ResizeMode.NoResize : ResizeMode.CanResize;
        MinWidth = next == DisplayMode.Normal ? 940 : windowed ? 480 : 240;
        MinHeight = next == DisplayMode.Normal ? 570 : windowed ? 300 : 135;
        if (next != DisplayMode.Normal)
        {
            Player.Margin = next switch
            {
                DisplayMode.Mini => new Thickness(6),
                DisplayMode.Windowed => new Thickness(6, 0, 6, 0),
                _ => default
            };
            Player.Width = Player.Height = double.NaN;
            Notice.Visibility = Visibility.Collapsed;
            if (IsActive) Player.Focus();
        }
        if (next == DisplayMode.Full)
        {
            var start = fromPixels.Transform(new Point(info.left, info.top));
            var end = fromPixels.Transform(new Point(info.right, info.bottom));
            Left = start.X;
            Top = start.Y;
            Width = end.X - start.X;
            Height = end.Y - start.Y;
        }
        else Bounds(WindowedBounds(info, fromPixels));
        if (next == DisplayMode.Normal || windowed)
        {
            if (restoreMaximised) WindowState = WindowState.Maximized;
            if (!windowed && view == "Guide") Guide.Focus();
            ResizeShell();
        }
        screen.Content = next == DisplayMode.Full ? "\uE73F" : "\uE740";
        screen.ToolTip = next == DisplayMode.Full ? "Exit full screen (Esc)" : "Full screen (F)";
        AutomationProperties.SetName(screen, (string)screen.ToolTip);
        ConfigureCompact(next == DisplayMode.Mini);
        videoVolume.Visibility = next == DisplayMode.Full || windowed ? Visibility.Visible : Visibility.Collapsed;
        RevealControls();
    }
    void Bounds(Rect rect) { Width = rect.Width; Height = rect.Height; Left = rect.Left; Top = rect.Top; }
    void TogglePause()
    {
        if (current == null) return;
        if (Video.State is PlaybackState.Error or PlaybackState.Ended) Play(current, live);
        else Video.TogglePause();
        RevealControls();
    }
    void Mute() { Video.Muted = !Video.Muted; speaker.Content = Video.Muted ? "\uE74F" : "\uE767"; Brief(Video.Muted ? "Muted" : "Sound on"); }
    void VolumeChange(int delta)
    {
        videoVolume.Value = Video.Volume + delta;
        if (Video.Muted) Mute();
        Brief($"Volume   {Video.Volume}%");
    }
    void Brief(string title)
    {
        PlayingText.Text = title;
        messageUntil = DateTime.Now.AddSeconds(2);
        RevealControls();
    }
    void RevealControls()
    {
        controlsUntil = DateTime.Now.AddSeconds(3);
        if (Transport.Visibility != Visibility.Visible) Transport.Visibility = Visibility.Visible;
    }
    void ShowClockControls()
    {
        if (mode is DisplayMode.Normal or DisplayMode.Windowed || !Transport.IsVisible || DateTime.Now <= controlsUntil || Transport.IsMouseOver ||
            draggingSeek || menuOpen || Video.State != PlaybackState.Playing ||
            keyboardControls && Transport.IsKeyboardFocusWithin) return;
        if (Transport.IsKeyboardFocusWithin) Player.Focus();
        Transport.Visibility = Visibility.Collapsed;
    }
    static string Stamp(long ms)
    {
        var t = TimeSpan.FromMilliseconds(Math.Clamp(ms, 0, 86_400_000_000));
        return t.TotalHours >= 1 ? $"{(int)t.TotalHours}:{t:mm\\:ss}" : t.ToString(@"mm\:ss");
    }
    void UpdateVideo()
    {
        if (current == null) return;
        var state = Video.State;
        pause.Content = state == PlaybackState.Playing ? "\uE769" : "\uE768";
        if (state == PlaybackState.Error && activeRecording == null && !triedTransport && live != null && live.Url.EndsWith(".m3u8", StringComparison.OrdinalIgnoreCase)
            && SourceFor(live.SourceId) is { Kind: "Xtream" } source && Video.ErrorMessage?.StartsWith("Playback failed") == true)
        {
            triedTransport = true;
            Brief("Trying MPEG-TS…");
            Video.Play(live.Url[..^5] + ".ts", 0, source.UserAgent);
            return;
        }
        if (lastState != state)
        {
            PowerForPlayback(state == PlaybackState.Playing);
            lastState = state;
            if (state == PlaybackState.Playing && live != null)
            {
                if (prefs.Recent.FirstOrDefault() != live.Id)
                {
                    prefs.Recent.Remove(live.Id);
                    prefs.Recent.Insert(0, live.Id);
                    prefs.Recent = prefs.Recent.Take(100).ToList();
                    Filter();
                    Save();
                }
                ShowDetails();
            }
            if (state == PlaybackState.Error)
            {
                RevealControls();
                ShowDetails();
                if (mode == DisplayMode.Normal) Toast(Video.ErrorMessage ?? "Could not play this channel.");
            }
            if (state == PlaybackState.Ended)
            {
                SaveProgress(true);
                RevealControls();
            }
            if (state == PlaybackState.Paused) RevealControls();
        }
        bool seekable = CanScrub;
        Seek.Visibility = seekable ? Visibility.Visible : Visibility.Collapsed;
        if (!seekable) ResetSeek();
        else
        {
            // libVLC applies seeks asynchronously. Don't snap back to a sample from before the seek.
            if (draggingSeek) return;
            if (seekTarget is long target && Environment.TickCount64 < seekUntil && Math.Abs(Video.PositionMs - target) > 1000) return;
            seekTarget = null;
            SetSeekValue(Video.PositionMs);
        }
        if (DateTime.Now >= messageUntil)
        {
            PlayingText.Text = state switch
            {
                PlaybackState.Error => Video.ErrorMessage + "  ·  Retry with Play",
                PlaybackState.Opening => "Connecting…",
                PlaybackState.Buffering => "Buffering…",
                PlaybackState.Ended => "Finished   ·   Replay",
                _ when activeRecording != null && live?.Id == activeRecording.ChannelId => $"● REC   ·   {current.Title}   ·   until {activeRecording.End.LocalDateTime:HH:mm}",
                _ => seekable ? $"{Stamp(Video.PositionMs)} / {Stamp(Video.DurationMs)}    {current.Title}" : current.Title
            };
            PlayingText.ToolTip = PlayingText.Text;
        }
        if (seekable && state == PlaybackState.Playing && Math.Abs(Video.PositionMs / 1000 - lastPosition) > 15)
        {
            lastPosition = (int)(Video.PositionMs / 1000);
            SaveProgress();
        }
    }

    void SaveProgress(bool ended = false)
    {
        if (current == null || live != null || !ended && (Video.DurationMs <= 0 || Video.PositionMs < 3000)) return;
        prefs.History.RemoveAll(h => h.Item.Id == current.Id);
        if (!ended && Video.State != PlaybackState.Ended && Video.PositionMs < Video.DurationMs * .96)
        {
            prefs.History.Insert(0, new Resume(current, Video.PositionMs, Video.DurationMs, DateTimeOffset.Now));
            prefs.History = prefs.History.Take(120).ToList();
        }
        Save();
    }
    void StopPlayback()
    {
        SaveProgress();
        ResetSeek();
        current = null;
        live = null;
        Video.Stop();
        Player.Visibility = Visibility.Collapsed;
        Guide.PlayingId = null;
        PowerForPlayback(false);
        if (mode != DisplayMode.Normal) Display(DisplayMode.Normal);
        Title = "Telly Ho!";
        if (view == "Guide") ShowDetails();
        if (view == "Offline" && !closing) Downloads();
    }
    async void Snapshot()
    {
        string folder = Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.MyPictures), "Telly Ho!");
        try
        {
            Directory.CreateDirectory(folder);
            if (await Video.SnapshotAsync(Path.Combine(folder, $"Frame {DateTime.Now:yyyyMMdd HHmmssfff}.png")))
            { Brief("Saved to Pictures / Telly Ho!"); return; }
        }
        catch (IOException) { }
        catch (UnauthorizedAccessException) { }
        Brief("No frame available");
    }
    void PlayerMenu(bool atPointer = false)
    {
        RevealControls();
        var m = Menu(atPointer ? Player : more, atPointer);
        m.Opened += (_, _) => menuOpen = true;
        m.Closed += (_, _) => { menuOpen = false; RevealControls(); };
        if (mode == DisplayMode.Mini)
        {
            Option(m, "Exit compact mode    Esc", ToggleMini);
            Option(m, (Topmost ? "✓  " : "") + "Always on top    T", TogglePin);
            Option(m, "Full screen    F", ToggleFull);
            Option(m, "Stop playback    S", StopPlayback);
        }
        else
        {
            if (mode == DisplayMode.Full) Option(m, "Exit full screen    Esc", ToggleFull);
            Option(m, "Compact mode    P", ToggleMini);
        }
        Option(m, "Save frame    Ctrl+S", Snapshot);
        if (live != null)
        {
            RecordingOption(m, live, LibraryState.At(live, DateTimeOffset.Now));
            Option(m, "Previous channel    Backspace", PreviousChannel);
            foreach (var id in prefs.Recent.Where(id => id != live.Id && channelMap.ContainsKey(id)).Take(6))
            {
                var c = channelMap[id];
                Option(m, c.Name, () => PlayChannel(c));
            }
        }
        if (current != null && live == null)
        {
            foreach (double speed in new[] { .75, 1, 1.25, 1.5, 2 })
                Option(m, (speed == Video.Speed ? "✓  " : "") + "Speed   " + speed + "×", () => Video.Speed = speed);
        }
        foreach (var track in Video.AudioTracks)
            Option(m, (Video.AudioTrack == track.Id ? "✓  " : "") + "Audio  ·  " + track.Name, () => Video.AudioTrack = track.Id);
        if (Video.SubtitleTracks.Count > 0)
        {
            Option(m, "Subtitles off", () => Video.SubtitleTrack = -1);
            foreach (var track in Video.SubtitleTracks)
                Option(m, (Video.SubtitleTrack == track.Id ? "✓  " : "") + "Subtitles  ·  " + track.Name, () => Video.SubtitleTrack = track.Id);
        }
        m.IsOpen = true;
    }
    void PreviousChannel()
    {
        var id = prefs.Recent.FirstOrDefault(s => s != live?.Id && channelMap.ContainsKey(s));
        if (id != null) PlayChannel(channelMap[id]);
        else Toast("No previous channel yet");
    }
    async void ShutdownPlayer(object? sender, CancelEventArgs e)
    {
        if (nativeStopped) return;
        e.Cancel = true;
        if (closing) return;
        if (!App.Smoke && !ConfirmExitWithRecordings()) return;
        if (!App.Smoke && queue.Count > 0 && MessageBox.Show(this, "Closing Telly Ho! cancels unfinished downloads. Completed videos will stay in Offline. Exit anyway?",
            "Downloads in progress", MessageBoxButton.YesNo, MessageBoxImage.Question, MessageBoxResult.No) != MessageBoxResult.Yes) return;
        closing = true;
        if (mode == DisplayMode.Mini) RememberCompactBounds();
        SaveProgress();
        Save();
        lifetime.Cancel();
        transferCts?.Cancel();
        clockTimer.Stop();
        SetThreadExecutionState(Continuous);
        await Task.Yield();
        await downloadPump;
        await recordingTask;
        try { await Video.StopAsync().WaitAsync(TimeSpan.FromSeconds(4)); } catch (TimeoutException) { }
        Video.Dispose();
        nativeStopped = true;
        Close();
    }
}
