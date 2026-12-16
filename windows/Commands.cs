using System.Windows;
using System.Windows.Controls;
using System.Windows.Controls.Primitives;
using System.Windows.Input;
using System.Windows.Media;
using System.Windows.Shell;

namespace TellyHo;

public partial class Shell
{
    Window Dialog(string title, double width, double height, out Grid body)
    {
        var window = new Window
        {
            Owner = this,
            Title = title,
            Icon = base.Icon,
            Width = Math.Min(width, SystemParameters.WorkArea.Width - 20),
            Height = Math.Min(height, SystemParameters.WorkArea.Height - 20),
            MinWidth = Math.Min(width, 385),
            MinHeight = Math.Min(255, height),
            ShowInTaskbar = false,
            WindowStartupLocation = WindowStartupLocation.CenterOwner,
            Foreground = White,
            Background = Ink,
            FontSize = 14,
            FontFamily = FontFamily,
            WindowStyle = WindowStyle.SingleBorderWindow
        };
        WindowChrome.SetWindowChrome(window, new WindowChrome { CaptionHeight = 0, ResizeBorderThickness = new Thickness(6), GlassFrameThickness = default });
        var panel = new DockPanel { Margin = new Thickness(22, 16, 22, 21) };
        var bar = new DockPanel { Margin = new Thickness(0, 0, 0, 16), Background = Brushes.Transparent };
        var dismiss = ButtonFor("\uE8BB", window.Close, "Glyph", "Close  ·  Esc");
        DockPanel.SetDock(dismiss, Dock.Right);
        bar.Children.Add(dismiss);
        bar.Children.Add(Label(title, 21, White, true));
        bar.MouseLeftButtonDown += (_, e) => { if (e.LeftButton == MouseButtonState.Pressed) window.DragMove(); };
        DockPanel.SetDock(bar, Dock.Top);
        panel.Children.Add(bar);
        body = new Grid();
        panel.Children.Add(body);
        window.Content = new Border { Child = panel, Background = Ink, BorderThickness = new Thickness(1), BorderBrush = BrushOf("#354759") };
        window.PreviewKeyDown += (_, e) => { if (e.Key == Key.Escape) { e.Handled = true; window.Close(); } };
        return window;
    }

    void HandleKeys(object sender, KeyEventArgs e)
    {
        if (!ready || closing) return;
        var ctrl = Keyboard.Modifiers == ModifierKeys.Control;
        if (Keyboard.FocusedElement is TextBoxBase or PasswordBox)
        {
            if (e.Key == Key.Escape && Keyboard.FocusedElement is TextBox input)
            {
                input.Clear();
                if (input == GroupQuery) Guide.Focus(); else Keyboard.ClearFocus();
                e.Handled = true;
            }
            return;
        }
        if (Keyboard.Modifiers.HasFlag(ModifierKeys.Alt)) return;
        if (e.Key == Key.Tab && mode != DisplayMode.Normal)
        {
            keyboardControls = true;
            RevealControls();
        }
        Action? command = (e.Key, ctrl) switch
        {
            (Key.K or Key.F, true) => Search,
            (Key.O, true) => () => OpenFile(),
            (Key.S, true) when current != null => Snapshot,
            (Key.OemComma, true) => () => Navigate("Settings"),
            (Key.B, true) => () => { slim = !slim; ResizeShell(); }
            ,
            (Key.D0, true) => () => Guide.ZoomTo(100),
            (Key.OemPlus or Key.Add, true) => () => Guide.ZoomTo(Guide.Zoom + 10),
            (Key.OemMinus or Key.Subtract, true) => () => Guide.ZoomTo(Guide.Zoom - 10),
            (Key.D1, true) => () => Navigate("Guide"),
            (Key.D2, true) => () => Navigate("Films"),
            (Key.D3, true) => () => Navigate("Series"),
            (Key.D4, true) => () => Navigate("Offline"),
            (Key.OemQuestion or Key.F1, false) => Help,
            (Key.Space, false) when current != null && Keyboard.FocusedElement is not Button => TogglePause,
            (Key.S, false) when current != null => StopPlayback,
            (Key.P, false) when current != null => ToggleMini,
            (Key.T, false) when mode == DisplayMode.Mini => TogglePin,
            (Key.M, false) when current != null => Mute,
            (Key.F or Key.F11, false) when current != null => ToggleFull,
            (Key.MediaPlayPause, false) => TogglePause,
            (Key.MediaStop, false) => StopPlayback,
            (Key.Back or Key.MediaPreviousTrack, false) => PreviousChannel,
            (Key.Escape, false) when mode == DisplayMode.Mini => ToggleMini,
            (Key.Escape, false) when mode == DisplayMode.Full => ToggleFull,
            (Key.Escape, false) when view != "Guide" => () => Navigate("Guide"),
            (Key.Escape, false) => () => Jump(DateTimeOffset.Now),
            (Key.H, false) when view == "Guide" && Guide.SelectedChannel is { } c => () => ToggleFavourite(c),
            (Key.Up or Key.Down, false) when mode != DisplayMode.Normal => () => VolumeChange(e.Key == Key.Up ? 5 : -5),
            (Key.Left or Key.Right, false) when mode != DisplayMode.Normal && Video.CanSeek => () =>
            {
                Video.Seek(Math.Max(0, Video.PositionMs + (e.Key == Key.Left ? -10000 : 10000)));
                RevealControls();
            }
            ,
            (Key.PageDown or Key.PageUp, false) when mode != DisplayMode.Normal && live != null => () =>
            {
                int i = visible.IndexOf(live) + (e.Key == Key.PageDown ? 1 : -1);
                if (i >= 0 && i < visible.Count) PlayChannel(visible[i]);
            }
            ,
            _ => null
        };
        if (command == null) return;
        e.Handled = true;
        if (!e.IsRepeat || e.Key is Key.Up or Key.Down or Key.Left or Key.Right) command();
    }
    void Help()
    {
        var d = Dialog("Keyboard & mouse", 580, 602, out var body);
        var list = new StackPanel();
        foreach (var (keys, action) in new[]{
            ("Ctrl + K","Search channels, schedules and titles"),
            ("Ctrl + 1 / 2 / 3 / 4","Guide, Films, Series, Offline"),
            ("Ctrl + O","Open a video, or drop one onto the window"),
            ("Ctrl + B","Hide or show channel groups"),
            ("Drag or Shift + wheel","Move through time in the guide"),
            ("Ctrl + wheel  /  Ctrl + 0","Zoom the guide or reset the scale"),
            ("Arrows  /  Enter","Browse and play"),
            ("Home  /  Ctrl + Home","Return to now or go to the first channel"),
            ("Right-click","Programme options or pin a group"),
            ("Ctrl + ↑ / ↓","Reorder groups or selected favourites"),
            ("H  /  Backspace","Toggle favourite or return to previous channel"),
            ("F  /  Double-click","Toggle full screen"),
            ("P  /  Esc","Toggle compact mode or return to the last view"),
            ("T","Toggle always on top in compact mode"),
            ("Drag video / edges","Move or resize the compact player"),
            ("Space  /  S","Play or pause, stop"),
            ("Wheel over video  /  M","Volume or mute"),
            ("←  →  /  PgUp  PgDn","Seek or change channel in full or compact mode"),
            ("Ctrl + S","Save a frame to Pictures / Telly Ho!"),
            ("Taskbar preview","Previous channel, play / pause and compact mode")})
        {
            var row = new DockPanel { Margin = new Thickness(0, 6, 0, 6) };
            var key = Label(keys, 14, Mint, true);
            key.Width = 178;
            row.Children.Add(key);
            row.Children.Add(Label(action));
            list.Children.Add(row);
        }
        body.Children.Add(new ScrollViewer { Content = list, VerticalScrollBarVisibility = ScrollBarVisibility.Auto });
        d.ShowDialog();
    }

    record Match(string Title, string Info, Action Open);
    void Search()
    {
        var d = Dialog("Search your library", 710, 568, out var body);
        var panel = new DockPanel();
        var query = new TextBox { FontSize = 17, Padding = new Thickness(12), Margin = new Thickness(0, 0, 0, 10) };
        DockPanel.SetDock(query, Dock.Top);
        panel.Children.Add(query);
        var caption = Text("Channels, programmes, films and series");
        DockPanel.SetDock(caption, Dock.Top);
        panel.Children.Add(caption);
        var list = new ListBox();
        panel.Children.Add(list);
        body.Children.Add(panel);
        int revision = 0;
        void Open(Match m) { d.Close(); m.Open(); }
        void Show(IEnumerable<Match> results)
        {
            list.Items.Clear();
            foreach (var result in results)
            {
                var stack = new StackPanel();
                stack.Children.Add(Label(result.Title, 15, White, true));
                stack.Children.Add(Label(result.Info, 13, Muted));
                var item = new ListBoxItem { Content = stack, Tag = result };
                item.MouseLeftButtonUp += (_, _) => Open(result);
                list.Items.Add(item);
            }
            if (list.Items.Count > 0) list.SelectedIndex = 0;
            caption.Text = list.Items.Count == 0 ? "No results. Try part of the name." : query.Text.Trim() == "" ? "Quick actions" : $"{list.Items.Count} matches     •     Enter to open";
        }
        void Quick() => Show(new Match[]{
            new("TV guide","Ctrl + 1",()=>Navigate("Guide")), new("Open a local video","Ctrl + O",()=>OpenFile()),
            new("Organise favourites","Add, remove and reorder channels",ManageFavourites),
            new("Add provider","Xtream Codes, M3U or Plex",()=>EditSource()), new("Keyboard shortcuts","F1",Help)});
        Quick();
        query.TextChanged += async (_, _) =>
        {
            var id = ++revision;
            var q = query.Text.Trim();
            if (q == "") { Quick(); return; }
            list.Items.Clear();
            caption.Text="Searching…";
            await Task.Delay(170);
            if (id != revision) return;
            var channelList = channels;
            var movies = films;
            var shows = series;
            var now = DateTimeOffset.Now;
            List<Match> hits = await Task.Run(() =>
            {
                bool Has(string title) => title.Contains(q, StringComparison.OrdinalIgnoreCase);
                List<Match> result = [];
                void Tune(Channel c, Programme? p = null)
                {
                    Navigate("Guide");
                    if (!visible.Contains(c)) { prefs.ReplayOnly = false; SelectGroup(""); }
                    Guide.SelectChannel(c.Id);
                    if (p != null) Guide.GoTo(p.Start.AddSeconds(1));
                    Guide.Focus();
                }
                foreach (var c in channelList.Where(c => Has(c.Name)).OrderByDescending(c => c.Favourite).Take(18))
                    result.Add(new(c.Name, "Channel    /    " + c.Group, () => Tune(c)));
                List<(Channel, Programme)> later = [];
                foreach (var c in channelList)
                {
                    if (id != Volatile.Read(ref revision)) return [];
                    int i = LibraryState.NextIndex(c, now);
                    foreach (var p in c.Shows.Skip(Math.Max(0, i - 1)).Take(12))
                    {
                        if (p.Start > now.AddHours(1)) break;
                        if (p.End > now && Has(p.Title)) result.Add(new(p.Title, c.Name + "    /    " + (p.Start <= now ? "On now" : p.Start.ToLocalTime().ToString("HH:mm")), () => Tune(c, p)));
                    }
                    if (result.Count >= 38) break;
                }
                foreach (var set in new[] { movies, shows })
                    foreach (var item in set.Where(t => Has(t.Title)).Take(12))
                        result.Add(new(item.Title, item.Kind == "film" ? "Film   " + item.Year : "Series   " + item.Year, () => OpenMedia(item)));
                foreach (var c in channelList)
                {
                    if (id != Volatile.Read(ref revision)) return [];
                    foreach (var p in c.Shows)
                    {
                        if ((p.End <= now || p.Start > now.AddHours(1)) && Has(p.Title)) later.Add((c, p));
                        if (later.Count == 32) break;
                    }
                    if (later.Count == 32) break;
                }
                foreach (var (c, p) in later.OrderBy(r => Math.Abs((r.Item2.Start - now).TotalMinutes)))
                    result.Add(new(p.Title, $"{c.Name}    /    {p.Start.ToLocalTime():ddd d MMM, HH:mm}", () => Tune(c, p)));
                return result;
            });
            if (id == revision && d.IsVisible) Show(hits);
        };
        d.PreviewKeyDown += (_, e) =>
        {
            if (e.Key is Key.Up or Key.Down && list.Items.Count > 0)
            {
                list.SelectedIndex = Math.Clamp(list.SelectedIndex + (e.Key == Key.Up ? -1 : 1), 0, list.Items.Count - 1);
                list.ScrollIntoView(list.SelectedItem);
                e.Handled = true;
            }
            if (e.Key == Key.Enter && list.SelectedItem is ListBoxItem { Tag: Match m }) { e.Handled = true; Open(m); }
        };
        d.Loaded += (_, _) => query.Focus();
        d.Closed += (_, _) => revision++;
        d.ShowDialog();
    }
}
