using System.Runtime.InteropServices;
using System.Windows;
using System.Windows.Automation;
using System.Windows.Controls;
using System.Windows.Input;
using System.Windows.Media;

namespace TellyHo;

public partial class Shell
{
    DisplayMode beforeCompact;

    void BindCompact()
    {
        pin.Click += (_, _) => TogglePin();
        exitCompact.Click += (_, _) => ToggleMini();
        Transport.MouseLeftButtonDown += (_, e) =>
        {
            if (!e.Handled && mode == DisplayMode.Mini) DragCompact();
        };
        Video.SizeChanged += (_, _) => UpdateCompactOverlay();
        Video.DpiChanged += (_, _) => UpdateCompactOverlay();
        Transport.SizeChanged += (_, _) => UpdateCompactOverlay();
        Transport.IsVisibleChanged += (_, _) => UpdateCompactOverlay();
        Activated += (_, _) => { if (mode == DisplayMode.Mini) RevealControls(); };
        StateChanged += (_, _) =>
        {
            if (mode == DisplayMode.Normal && WindowState != WindowState.Minimized)
                maximised = WindowState == WindowState.Maximized;
        };
    }

    void DragCompact()
    {
        if (mode != DisplayMode.Mini || Mouse.LeftButton != MouseButtonState.Pressed) return;
        Player.Focus();
        DragMove();
        RevealControls();
    }

    void ConfigureCompact(bool compact)
    {
        CompactFrame.Visibility = CompactControls.Visibility = compact ? Visibility.Visible : Visibility.Collapsed;
        screen.Visibility = mini.Visibility = stop.Visibility = compact ? Visibility.Collapsed : Visibility.Visible;
        PlayingText.Cursor = compact ? Cursors.SizeAll : Cursors.Arrow;
        PlayingText.FontSize = compact ? 12 : 14;
        PlayingText.Margin = new Thickness(compact ? 4 : 8, 0, compact ? 4 : 8, 0);
        Transport.Padding = compact ? new Thickness(3) : new Thickness(8, 5, 8, 5);
        pause.Padding = speaker.Padding = more.Padding = compact ? new Thickness(5) : new Thickness(7, 5, 7, 5);
        Grid.SetRowSpan(Video, compact ? 2 : 1);
        Video.DragRequested -= DragCompact;
        if (compact)
        {
            Video.DragRequested += DragCompact;
            if (Video.State == PlaybackState.Playing) Brief("Drag video to move");
        }
        UpdateCompactOverlay();
        UpdatePin();
    }

    void UpdateCompactOverlay()
    {
        bool compact = mode == DisplayMode.Mini;
        PlayingText.Visibility = compact && Video.ActualWidth < 276 ? Visibility.Collapsed : Visibility.Visible;
        Video.CoverBottom(compact && Transport.IsVisible ? Transport.ActualHeight : 0);
    }

    void TogglePin()
    {
        if (mode != DisplayMode.Mini) return;
        Topmost = prefs.CompactPinned = !Topmost;
        UpdatePin();
        Brief(Topmost ? "Always on top" : "Unpinned");
        Save();
    }

    void UpdatePin()
    {
        Highlight(pin, Topmost);
        PinCaption.Text = Topmost ? "On top" : "Pin";
        PinLamp.Visibility = Topmost ? Visibility.Visible : Visibility.Collapsed;
        pin.ToolTip = Topmost ? "Turn off always on top (T)" : "Keep this player on top (T)";
        AutomationProperties.SetName(pin, (string)pin.ToolTip);
    }

    void RememberCompactBounds()
    {
        var bounds = RestoreBounds;
        if (bounds.IsEmpty) return;
        prefs.CompactWidth = bounds.Width;
        prefs.CompactHeight = bounds.Height;
        prefs.CompactLeft = bounds.Left;
        prefs.CompactTop = bounds.Top;
    }

    [StructLayout(LayoutKind.Sequential)]
    struct MonitorPoint { public int x, y; }
    [DllImport("user32.dll")] static extern nint MonitorFromPoint(MonitorPoint point, int flags);

    Rect WindowedBounds(MonitorData active, Matrix fromPixels)
    {
        bool compact = mode == DisplayMode.Mini;
        bool windowed = mode == DisplayMode.Windowed;
        var saved = windowed ? movieWindow : regular;
        if (compact)
        {
            saved = prefs.CompactWidth > 0 && prefs.CompactHeight > 0
                ? new Rect(prefs.CompactLeft, prefs.CompactTop, prefs.CompactWidth, prefs.CompactHeight)
                : Rect.Empty;
        }
        bool restorePosition = false;
        if (!saved.IsEmpty)
        {
            var toPixels = fromPixels;
            toPixels.Invert();
            var centre = toPixels.Transform(new Point(saved.Left + saved.Width / 2, saved.Top + saved.Height / 2));
            var monitor = MonitorFromPoint(new MonitorPoint { x = (int)centre.X, y = (int)centre.Y }, 0);
            var previous = new MonitorData { size = Marshal.SizeOf<MonitorData>() };
            restorePosition = monitor != 0 && GetMonitorInfo(monitor, ref previous);
            if (restorePosition && !compact) return saved;
            if (restorePosition) active = previous;
        }
        // Restore on the current monitor if the previous one has been disconnected.
        var work = active.workRight <= active.workLeft || active.workBottom <= active.workTop
            ? SystemParameters.WorkArea
            : new Rect(fromPixels.Transform(new Point(active.workLeft, active.workTop)),
                fromPixels.Transform(new Point(active.workRight, active.workBottom)));
        if (windowed)
        {
            double initialWidth = Math.Min(960, Math.Min(work.Width * .85, (work.Height * .85 - 120) * 16 / 9));
            double videoWidth = Math.Max(MinWidth, initialWidth);
            double videoHeight = Math.Max(MinHeight, videoWidth * 9 / 16 + 120);
            return new Rect(work.Left + (work.Width - videoWidth) / 2, work.Top + (work.Height - videoHeight) / 2,
                videoWidth, videoHeight);
        }
        // The initial picture is 384 × 216 with a six-pixel resize border.
        double width = Math.Min(saved.IsEmpty ? 396 : Math.Max(MinWidth, saved.Width), work.Width);
        double height = Math.Min(saved.IsEmpty ? 228 : Math.Max(MinHeight, saved.Height), work.Height);
        double rightmost = Math.Max(work.Left, work.Right - width);
        double lowest = Math.Max(work.Top, work.Bottom - height);
        double left = restorePosition ? saved.Left : rightmost - 18;
        double top = restorePosition ? saved.Top : lowest - 18;
        return new Rect(Math.Clamp(left, work.Left, rightmost), Math.Clamp(top, work.Top, lowest), width, height);
    }
}
