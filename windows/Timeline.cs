using System.Globalization;
using System.Windows;
using System.Windows.Automation;
using System.Windows.Automation.Peers;
using System.Windows.Controls;
using System.Windows.Controls.Primitives;
using System.Windows.Input;
using System.Windows.Media;
using System.Windows.Threading;

namespace TellyHo;

public sealed class Timeline : FrameworkElement
{
    private const double Header = 36, Row = 48, Gutter = 12;
    private double PixelsPerMinute => 6.4 * Zoom / 100;
    public int Zoom { get; private set; } = 100;
    public event Action<int>? ZoomChanged;
    public void ZoomTo(int percent)
    {
        int next = Math.Clamp(percent, 50, 200);
        if (next == Zoom) return;
        double x = X(cursor);
        Zoom = next;
        origin = cursor.AddMinutes(-(x - RailWidth) / PixelsPerMinute);
        ZoomChanged?.Invoke(next);
        InvalidateVisual();
    }
    private const int LeadMinutes = 15;
    private static readonly Typeface Face = new(new FontFamily("Segoe UI"), FontStyles.Normal,
        FontWeights.SemiBold, FontStretches.Normal);
    private static readonly Brush Ink = Colour("#0B111A"), Mint = Colour("#43E1C2"), White = Colour("#F1F6FC");
    private static readonly Brush Muted = Colour("#A7B9CC"), Rail = Colour("#111A25"), Mark = Colour("#202E3C");
    private static readonly Brush OnAir = Colour("#243448"), Later = Colour("#192534"), Past = Colour("#151F2C");
    private static readonly Brush Highlight = Colour("#32455B"), ActiveRail = Colour("#203C45");
    private static readonly Brush Needle = Colour("#9143E1C2"), Thumb = Colour("#52647A");
    private static readonly Geometry Heart = Geometry.Parse("M6,11 C4,9 0,6 0,3.5 C0,0 4,-1 6,2 C8,-1 12,0 12,3.5 C12,6 8,9 6,11Z");
    private static readonly Geometry Replay = Geometry.Parse("M1,1 V5 H5 M1,5 A5,5 0 1 1 1.5,9 M6,3 V6 L8.5,7.5");
    private static readonly Pen IconPen = new(Mint, 1.35);

    private IReadOnlyList<Channel> channels = [];
    private int row;
    private double scroll;
    private DateTimeOffset cursor = DateTimeOffset.UtcNow;
    public DateTimeOffset CursorTime => cursor.ToLocalTime();
    private DateTimeOffset origin = DateTimeOffset.UtcNow.AddMinutes(-LeadMinutes);
    private bool followNow = true;
    private string? playingId;
    private readonly Action redraw;
    private readonly Dictionary<(string, double, double, Brush, int), FormattedText> labels = [];
    private double pixelsPerDip;

    private Point? pressed;
    private bool dragging, thumbDragging, horizontal;
    private double startScroll;
    private DateTimeOffset startTime;
    private (int Row, bool Station, DateTimeOffset Start)? hover;
    private readonly DispatcherTimer hoverDelay = new() { Interval = TimeSpan.FromMilliseconds(550) };
    private readonly ToolTip preview = new()
    {
        Placement = PlacementMode.Mouse,
        Background = Rail,
        Foreground = White,
        BorderBrush = Thumb,
        Padding = new Thickness(12, 8, 12, 8),
        IsHitTestVisible = false
    };

    public Timeline()
    {
        Focusable = true;
        ClipToBounds = true;
        FocusVisualStyle = null;
        redraw = InvalidateVisual;
        IsKeyboardFocusedChanged += (_, _) => InvalidateVisual();
        IsVisibleChanged += (_, _) => ClearHover();
        hoverDelay.Tick += (_, _) => ShowPreview();
        AutomationProperties.SetName(this, "TV guide");
    }

    protected override AutomationPeer OnCreateAutomationPeer() => new FrameworkElementAutomationPeer(this);

    public event Action? SelectionChanged;
    public event Action? Activated;
    public event Action? ActionsRequested;
    public Channel? SelectedChannel => row < channels.Count ? channels[row] : null;
    public Programme? SelectedProgramme { get; private set; }
    public bool ShowFavouriteBadges { get; set; } = true;
    public HashSet<(string Channel, DateTimeOffset Start)> Scheduled { get; set; } = [];
    public string? PlayingId
    {
        get => playingId;
        set
        {
            if (value == playingId) return;
            playingId = value;
            InvalidateVisual();
        }
    }

    private double RailWidth => Math.Round(Math.Clamp(ActualWidth * 0.21, 170, 264));
    private double BodyHeight => Math.Max(0, ActualHeight - Header);
    private double MaxScroll => Math.Max(0, channels.Count * Row - BodyHeight);
    private double RightEdge => ActualWidth - (MaxScroll > 0 ? Gutter : 0);
    private double Minutes => Math.Max(0, RightEdge - RailWidth) / PixelsPerMinute;
    private double X(DateTimeOffset time) => RailWidth + (time - origin).TotalMinutes * PixelsPerMinute;
    private DateTimeOffset At(double x) => origin.AddMinutes((x - RailWidth) / PixelsPerMinute);
    private double ThumbHeight => Math.Min(BodyHeight, Math.Max(30, BodyHeight * BodyHeight / (MaxScroll + BodyHeight)));
    private double ThumbTop => Header + scroll / MaxScroll * (BodyHeight - ThumbHeight);

    public void SetChannels(IReadOnlyList<Channel> channels, string? selectedId = null)
    {
        selectedId ??= SelectedChannel?.Id;
        this.channels = channels;
        row = Math.Max(0, FindChannel(selectedId));
        ClearHover();
        RevealRow();
        UpdateSelection();
    }

    private int FindChannel(string? id)
    {
        if (id != null)
        {
            for (int i = 0; i < channels.Count; i++)
            {
                if (channels[i].Id == id) return i;
            }
        }
        return -1;
    }

    public void SelectChannel(string id)
    {
        int index = FindChannel(id);
        if (index < 0) return;
        row = index;
        GoTo(DateTimeOffset.UtcNow);
    }

    public void GoTo(DateTimeOffset time)
    {
        ClearHover();
        followNow = Math.Abs((time - DateTimeOffset.UtcNow).TotalSeconds) < 60;
        cursor = LimitTime(time);
        origin = cursor.AddMinutes(-LeadMinutes);
        RevealRow();
        UpdateSelection();
    }

    private static DateTimeOffset LimitTime(DateTimeOffset time) =>
        new(Math.Clamp(time.UtcTicks, TimeSpan.TicksPerDay, DateTimeOffset.MaxValue.UtcTicks - TimeSpan.TicksPerDay),
            TimeSpan.Zero);

    public void Tick()
    {
        if (followNow && !dragging)
        {
            cursor = DateTimeOffset.UtcNow;
            origin = cursor.AddMinutes(-LeadMinutes);
            UpdateSelection(false);
        }
        else InvalidateVisual();
    }

    private void UpdateSelection(bool notify = true)
    {
        var previous = SelectedProgramme;
        var channel = SelectedChannel;
        SelectedProgramme = channel == null ? null : SlotAt(channel, cursor).Show;
        InvalidateVisual();
        if (notify || previous != SelectedProgramme)
        {
            AutomationProperties.SetName(this, channel == null ? "TV guide"
                : $"{channel.Name}, {SelectedProgramme?.Title ?? "No programme information"}");
            SelectionChanged?.Invoke();
        }
    }

    private void RevealRow()
    {
        scroll = Math.Clamp(scroll, row * Row - Math.Max(0, BodyHeight - Row), row * Row);
        scroll = Math.Clamp(scroll, 0, MaxScroll);
    }

    protected override void OnRenderSizeChanged(SizeChangedInfo sizeInfo)
    {
        base.OnRenderSizeChanged(sizeInfo);
        RevealRow();
        if (Minutes > 0 && X(cursor) >= RightEdge) origin = cursor.AddMinutes(-Math.Min(LeadMinutes, Minutes / 2));
    }

    // A gap is one selectable cell. Hit testing, keyboard movement and painting use the same boundaries.
    private readonly record struct Slot(DateTimeOffset Start, DateTimeOffset End, Programme? Show);

    private static Slot SlotAt(Channel channel, DateTimeOffset time)
    {
        var shows = channel.Shows;
        int index = LibraryState.NextIndex(channel, time);
        var next = index < shows.Count ? shows[index].Start : DateTimeOffset.MaxValue;
        if (index == 0) return new(DateTimeOffset.MinValue, next, null);
        var show = shows[index - 1];
        return time < show.End
            ? new(show.Start, show.End < next ? show.End : next, show)
            : new(show.End, next, null);
    }

    private void StepTime(int direction)
    {
        if (SelectedChannel is not { } channel) return;
        var slot = SlotAt(channel, cursor);
        var target = direction > 0 ? slot.End
            : slot.Start == DateTimeOffset.MinValue ? slot.Start : slot.Start.AddTicks(-1);
        if (slot.Show == null && Math.Abs((target - cursor).TotalMinutes) > 30)
        {
            target = cursor.AddMinutes(30 * direction);
        }
        var adjacent = SlotAt(channel, target);
        var now = DateTimeOffset.UtcNow;
        if (adjacent.Show != null)
        {
            target = adjacent.Start;
            if (now >= adjacent.Start && now < adjacent.End) target = now;
        }
        target = LimitTime(target);
        followNow = target == now;
        if (adjacent == slot && slot.Show == null) origin += target - cursor;
        cursor = target;
        double margin = Math.Min(24, Minutes / 2);
        if (cursor < origin || followNow) origin = cursor.AddMinutes(-LeadMinutes);
        else if (cursor > origin.AddMinutes(Minutes - margin)) origin = cursor.AddMinutes(margin - Minutes);
    }

    protected override void OnKeyDown(KeyEventArgs e)
    {
        base.OnKeyDown(e);
        if (e.Handled || channels.Count == 0) return;
        ClearHover();
        int page = Math.Max(1, (int)(BodyHeight / Row));
        switch (e.Key)
        {
            case Key.Up: row--; break;
            case Key.Down: row++; break;
            case Key.PageUp: row -= page; break;
            case Key.PageDown: row += page; break;
            case Key.Home when Keyboard.Modifiers.HasFlag(ModifierKeys.Control): row = 0; break;
            case Key.End: row = channels.Count - 1; break;
            case Key.Home: GoTo(DateTimeOffset.UtcNow); e.Handled = true; return;
            case Key.Left: StepTime(-1); break;
            case Key.Right: StepTime(1); break;
            case Key.Enter:
            case Key.Apps:
            case Key.F10 when Keyboard.Modifiers.HasFlag(ModifierKeys.Shift):
                if (!e.IsRepeat)
                {
                    if (e.Key == Key.Enter) Activated?.Invoke();
                    else ActionsRequested?.Invoke();
                }
                e.Handled = true;
                return;
            default: return;
        }
        row = Math.Clamp(row, 0, channels.Count - 1);
        RevealRow();
        UpdateSelection();
        e.Handled = true;
    }

    private void Pan(double offset, DateTimeOffset start)
    {
        start = LimitTime(start);
        int previousRow = row;
        scroll = Math.Clamp(Math.Round(offset), 0, MaxScroll);
        int first = Math.Min(channels.Count - 1, (int)Math.Ceiling(scroll / Row));
        int last = Math.Min(channels.Count - 1, (int)((scroll + BodyHeight) / Row) - 1);
        row = Math.Clamp(row, first, Math.Max(first, last));
        if (origin != start)
        {
            followNow = false;
            cursor += start - origin;
            origin = start;
        }
        ClearHover();
        UpdateSelection(row != previousRow);
    }

    protected override void OnMouseWheel(MouseWheelEventArgs e)
    {
        base.OnMouseWheel(e);
        if (channels.Count == 0 || IsMouseCaptured) return;
        double steps = e.Delta / 120.0;
        if (Keyboard.Modifiers.HasFlag(ModifierKeys.Control)) ZoomTo(Zoom + Math.Sign(steps) * 10);
        else if (Keyboard.Modifiers.HasFlag(ModifierKeys.Shift)) Pan(scroll, origin.AddMinutes(-30 * steps));
        else Pan(scroll - Row * 3 * steps, origin);
        e.Handled = true;
    }

    private int HitRow(Point point) => point.Y < Header || point.Y >= ActualHeight || point.X < 0 || point.X >= RightEdge
        ? -1 : (int)((point.Y - Header + scroll) / Row);

    private void ClearHover()
    {
        if (hover == null) return;
        hover = null;
        hoverDelay.Stop();
        preview.IsOpen = false;
        InvalidateVisual();
    }

    private void ShowPreview()
    {
        hoverDelay.Stop();
        if (hover is not { } hit || hit.Row >= channels.Count || !IsMouseOver || !IsVisible) return;
        var channel = channels[hit.Row];
        var message = channel.Name;
        if (hit.Station)
        {
            if (channel.Group.Length > 0) message += $"\n{channel.Group}";
            if (channel.CatchupDays > 0) message += $"\nCatch-up · {channel.CatchupDays}d";
        }
        else
        {
            var slot = SlotAt(channel, At(Mouse.GetPosition(this).X));
            if (slot.Start != hit.Start || slot.Show is not { } show) return;
            message += $"   {show.Start.ToLocalTime():HH:mm} – {show.End.ToLocalTime():HH:mm}\n{show.Title}";
        }
        preview.Content = new TextBlock { Text = message, MaxWidth = 360, TextWrapping = TextWrapping.Wrap, FontSize = 14 };
        preview.PlacementTarget = this;
        preview.IsOpen = true;
    }

    protected override void OnMouseDown(MouseButtonEventArgs e)
    {
        base.OnMouseDown(e);
        if (channels.Count == 0 || e.ChangedButton is not (MouseButton.Left or MouseButton.Right)) return;
        ClearHover();
        Focus();
        e.Handled = true;
        if (e.ChangedButton == MouseButton.Right || !CaptureMouse()) return;
        var point = e.GetPosition(this);
        pressed = point;
        startTime = origin;
        thumbDragging = point.X >= RightEdge && point.Y >= Header && MaxScroll > 0;
        dragging = thumbDragging;
        if (thumbDragging && (point.Y < ThumbTop || point.Y > ThumbTop + ThumbHeight))
        {
            Pan((point.Y - Header - ThumbHeight / 2) * MaxScroll / Math.Max(1, BodyHeight - ThumbHeight), origin);
        }
        startScroll = scroll;
        InvalidateVisual();
    }

    protected override void OnMouseMove(MouseEventArgs e)
    {
        base.OnMouseMove(e);
        var point = e.GetPosition(this);
        if (pressed is { } start && IsMouseCaptured)
        {
            var delta = point - start;
            if (!dragging)
            {
                if (Math.Abs(delta.X) <= SystemParameters.MinimumHorizontalDragDistance &&
                    Math.Abs(delta.Y) <= SystemParameters.MinimumVerticalDragDistance) return;
                horizontal = start.X >= RailWidth && (start.Y < Header || Math.Abs(delta.X) > Math.Abs(delta.Y));
                dragging = true;
            }
            if (channels.Count == 0) return;
            Cursor = thumbDragging ? Cursors.SizeNS : Cursors.ScrollAll;
            if (thumbDragging)
            {
                Pan(startScroll + delta.Y * MaxScroll / Math.Max(1, BodyHeight - ThumbHeight), origin);
            }
            else
            {
                Pan(!horizontal && start.Y >= Header ? startScroll - delta.Y : startScroll,
                    horizontal ? startTime.AddMinutes(-delta.X / PixelsPerMinute) : startTime);
            }
            return;
        }
        int index = HitRow(point);
        bool station = point.X < RailWidth;
        (int, bool, DateTimeOffset)? next = index < 0 || index >= channels.Count ? null
            : (index, station, station ? default : SlotAt(channels[index], At(point.X)).Start);
        Cursor = next != null ? Cursors.Hand : point.Y < Header && !station ? Cursors.SizeWE : Cursors.Arrow;
        if (next == hover) return;
        ClearHover();
        hover = next;
        if (hover != null) hoverDelay.Start();
        InvalidateVisual();
    }

    protected override void OnMouseLeave(MouseEventArgs e)
    {
        base.OnMouseLeave(e);
        ClearHover();
    }

    protected override void OnLostMouseCapture(MouseEventArgs e)
    {
        base.OnLostMouseCapture(e);
        pressed = null;
        dragging = thumbDragging = false;
        Cursor = Cursors.Arrow;
        InvalidateVisual();
    }

    protected override void OnMouseUp(MouseButtonEventArgs e)
    {
        base.OnMouseUp(e);
        bool right = e.ChangedButton == MouseButton.Right;
        if (!right && (e.ChangedButton != MouseButton.Left || pressed == null)) return;
        e.Handled = true;
        var point = e.GetPosition(this);
        bool click = !dragging;
        if (IsMouseCaptured) ReleaseMouseCapture();
        if (!click || channels.Count == 0) return;
        int index = HitRow(point);
        if (index < 0 || index >= channels.Count) return;
        row = index;
        if (point.X < RailWidth) GoTo(DateTimeOffset.UtcNow);
        else
        {
            cursor = At(point.X);
            var slot = SlotAt(channels[row], cursor);
            var now = DateTimeOffset.UtcNow;
            followNow = followNow && slot.Start <= now && now < slot.End;
            if (followNow) cursor = now;
            RevealRow();
            UpdateSelection();
        }
        if (right) ActionsRequested?.Invoke();
        else Activated?.Invoke();
    }

    protected override void OnRender(DrawingContext dc)
    {
        dc.DrawRectangle(Ink, null, new Rect(RenderSize));
        double dpi = VisualTreeHelper.GetDpi(this).PixelsPerDip;
        if (dpi != pixelsPerDip)
        {
            pixelsPerDip = dpi;
            labels.Clear();
        }
        if (channels.Count == 0)
        {
            Label(dc, "No matching channels", 0, ActualHeight / 2, ActualWidth, 16, Muted, true);
            return;
        }
        var now = DateTimeOffset.UtcNow;
        double marker = Math.Round(X(now));
        bool showClock = marker >= RailWidth && marker < RightEdge;
        DrawHeader(dc, marker, showClock, now);
        if (BodyHeight <= 0) return;

        dc.PushClip(new RectangleGeometry(new Rect(0, Header, ActualWidth, BodyHeight)));
        int first = (int)(scroll / Row);
        double y = Header + Math.Round(first * Row - scroll);
        for (int index = first; index < channels.Count && y < ActualHeight; index++, y += Row)
        {
            DrawStation(dc, channels[index], index, y);
            DrawListings(dc, channels[index], index, y, now);
        }
        if (showClock)
        {
            dc.DrawRectangle(Needle, null, new Rect(marker, Header, 1, Math.Min(y, ActualHeight) - Header));
        }
        if (MaxScroll > 0)
        {
            dc.DrawRoundedRectangle(thumbDragging ? Mint : Thumb, null,
                new Rect(RightEdge + 3, ThumbTop, 6, ThumbHeight), 3, 3);
        }
        dc.Pop();
    }

    private void DrawHeader(DrawingContext dc, double marker, bool showClock, DateTimeOffset now)
    {
        dc.DrawRectangle(Rail, null, new Rect(0, 0, ActualWidth, Header - 2));
        Label(dc, "Channel", 14, 17, RailWidth - 78, 13, Muted);
        Label(dc, Zoom + "%", RailWidth - 57, 17, 45, 12, Muted, true);
        if (RightEdge - RailWidth < 60) return;
        double clockX = Math.Clamp(marker - 28, RailWidth, RightEdge - 56);
        long halfHour = TimeSpan.TicksPerMinute * 30;
        var tick = origin.AddTicks(-(origin.ToLocalTime().TimeOfDay.Ticks % halfHour));
        for (; X(tick) < RightEdge - 46; tick = tick.AddMinutes(30))
        {
            double x = Math.Round(X(tick));
            if (x < RailWidth || showClock && x < clockX + 64 && x + 56 > clockX) continue;
            dc.DrawRectangle(Thumb, null, new Rect(x, 23, 1, 11));
            Label(dc, tick.ToLocalTime().ToString("HH:mm"), x + 7, 17, 46, 13, Muted);
        }
        if (!showClock) return;
        dc.DrawRoundedRectangle(Mint, null, new Rect(clockX, 4, 56, 26), 6, 6);
        dc.DrawRectangle(Mint, null, new Rect(marker, 29, 1, 7));
        Label(dc, now.ToLocalTime().ToString("HH:mm"), clockX, 17, 56, 13, Ink, true);
    }

    private void DrawStation(DrawingContext dc, Channel channel, int index, double y)
    {
        bool selected = row == index;
        bool playing = PlayingId == channel.Id;
        bool over = hover is { Station: true } h && h.Row == index;
        dc.DrawRoundedRectangle(over ? Highlight : selected ? ActiveRail : Rail, null,
            new Rect(0, y, RailWidth - 2, Row - 2), 4, 4);
        if (selected && IsKeyboardFocused)
        {
            dc.DrawRoundedRectangle(Mint, null, new Rect(0, y + 7, 3, Row - 16), 1.5, 1.5);
        }
        double mid = y + Row / 2 - 1;
        dc.DrawRoundedRectangle(Mark, null, new Rect(9, mid - 17, 38, 34), 6, 6);
        var logo = Art.Get(channel.Logo, 96, redraw);
        if (logo is { Width: > 0, Height: > 0 })
        {
            double scale = Math.Min(34 / logo.Width, 30 / logo.Height);
            double w = logo.Width * scale, hgt = logo.Height * scale;
            dc.DrawImage(logo, new Rect(28 - w / 2, mid - hgt / 2, w, hgt));
        }
        else
        {
            var words = channel.Name.Split(' ', 3, StringSplitOptions.RemoveEmptyEntries);
            string initials = words.Length > 1
                ? StringInfo.GetNextTextElement(words[0]) + StringInfo.GetNextTextElement(words[1])
                : string.Concat(channel.Name.EnumerateRunes().Take(3));
            Label(dc, initials.ToUpperInvariant(), 10, mid, 36, 11, White, true);
        }
        if (ShowFavouriteBadges && channel.Favourite) Badge(dc, Heart, mid - 15);
        if (channel.CatchupDays > 0) Badge(dc, Replay, mid + 15);
        Label(dc, channel.Name, 58, mid, RailWidth - (playing ? 90 : 68), 14, selected || playing ? Mint : White);
        if (playing)
        {
            dc.DrawRectangle(Mint, null, new Rect(RailWidth - 24, mid - 3, 3, 7));
            dc.DrawRectangle(Mint, null, new Rect(RailWidth - 19, mid - 7, 3, 15));
            dc.DrawRectangle(Mint, null, new Rect(RailWidth - 14, mid - 5, 3, 11));
        }
    }

    private static void Badge(DrawingContext dc, Geometry symbol, double y)
    {
        dc.DrawEllipse(Ink, null, new Point(45, y), 8, 8);
        dc.PushTransform(new TranslateTransform(39, y - 6));
        if (symbol == Heart) dc.DrawGeometry(Mint, null, symbol);
        else dc.DrawGeometry(null, IconPen, symbol);
        dc.Pop();
    }

    private void DrawListings(DrawingContext dc, Channel channel, int index, double y, DateTimeOffset now)
    {
        var end = origin.AddMinutes(Minutes);
        for (var time = origin; time < end;)
        {
            var slot = SlotAt(channel, time);
            double x = Math.Round(X(time));
            double width = Math.Min(RightEdge, Math.Round(X(slot.End))) - x - 2;
            time = slot.End;
            if (width <= 0) continue;
            bool selected = index == row && cursor >= slot.Start && cursor < slot.End;
            bool over = hover == (index, false, slot.Start);
            bool live = now >= slot.Start && now < slot.End;
            var fill = selected ? White : over ? Highlight : slot.Show == null ? Rail
                : live ? OnAir : slot.End <= now ? Past : Later;
            var colour = selected ? Ink : slot.Show == null || slot.End <= now ? Muted : White;
            dc.DrawRoundedRectangle(fill, null, new Rect(x, y, width, Row - 2), 4, 4);
            bool recording = width > 24 && Scheduled.Contains((channel.Id, slot.Start));
            if (recording) dc.DrawEllipse(Brushes.IndianRed, null, new Point(x + 11, y + Row / 2 - 1), 4, 4);
            double inset = recording ? 22 : 10;
            Label(dc, slot.Show?.Title ?? "No programme information", x + inset, y + Row / 2 - 1,
                width - inset - 10, 14, colour, lines: 2);
        }
    }

    private void Label(DrawingContext dc, string value, double x, double mid, double width, double size,
        Brush brush, bool centre = false, int lines = 1)
    {
        if (width < 12 || string.IsNullOrEmpty(value)) return;
        var key = (value, width, size, brush, lines);
        if (!labels.TryGetValue(key, out var text))
        {
            if (labels.Count >= 768) labels.Clear();
            text = new FormattedText(value, CultureInfo.CurrentUICulture, FlowDirection.LeftToRight,
                Face, size, brush, pixelsPerDip)
            {
                MaxTextWidth = width,
                MaxLineCount = lines,
                Trimming = TextTrimming.CharacterEllipsis
            };
            labels[key] = text;
        }
        if (centre) x += (width - text.Width) / 2;
        dc.DrawText(text, new Point(Math.Round(x), Math.Round(mid - text.Height / 2)));
    }

    private static Brush Colour(string hex)
    {
        var brush = new SolidColorBrush((Color)ColorConverter.ConvertFromString(hex));
        brush.Freeze();
        return brush;
    }
}
