using System.IO;
using System.Windows;
using System.Windows.Controls;
using System.Windows.Input;
using System.Windows.Media;
using System.Windows.Threading;
using System.Windows.Controls.Primitives;
using System.Windows.Shell;

namespace TellyHo;

public partial class Shell : Window
{
    static readonly Brush Mint = BrushOf("#43E1C2"), Ink = BrushOf("#0B111A"), Muted = BrushOf("#9BADBF"), PanelBg = BrushOf("#192531"), Active = BrushOf("#153633"), White = BrushOf("#F0F5FC");
    static Brush BrushOf(string colour)
    {
        var b = (Brush)new BrushConverter().ConvertFromString(colour)!;
        b.Freeze();
        return b;
    }

    static StackPanel Row() => new() { Orientation = Orientation.Horizontal, VerticalAlignment = VerticalAlignment.Center };
    static TextBlock Label(string text, double size = 14, Brush? colour = null, bool bold = false) =>
        new()
        {
            Text = text,
            Foreground = colour ?? White,
            FontSize = size,
            FontWeight = bold ? FontWeights.SemiBold : FontWeights.Normal,
            VerticalAlignment = VerticalAlignment.Center,
            TextTrimming = TextTrimming.CharacterEllipsis
        };
    static TextBlock Text(string text, double size = 14, Brush? colour = null)
    {
        var block = Label(text, size, colour ?? Muted);
        block.TextWrapping = TextWrapping.Wrap;
        block.Margin = new Thickness(0, 4, 0, 10);
        return block;
    }
    new static TextBlock Icon(string glyph, int size = 16)
        => new() { FontFamily = new FontFamily("Segoe MDL2 Assets"), FontSize = size, Text = glyph, VerticalAlignment = VerticalAlignment.Center };
    Button ButtonFor(string text, Action click, string? style = null, string? tip = null)
    {
        var b = new Button { Content = text, ToolTip = tip, Margin = new Thickness(0, 0, 6, 0) };
        if (style != null) b.Style = (Style)FindResource(style);
        b.Click += (_, _) => click();
        return b;
    }
    static void Highlight(Button button, bool selected)
    {
        button.Background = selected ? Active : Brushes.Transparent;
        button.Foreground = selected ? Mint : White;
    }
    static ContextMenu Menu(FrameworkElement target, bool mouse = false) => new()
    {
        PlacementTarget = target,
        Placement = mouse ? PlacementMode.MousePoint : PlacementMode.Bottom,
        MinWidth = 180
    };
    static void Option(ContextMenu menu, string title, Action action)
    {
        var item = new MenuItem { Header = title };
        item.Click += (_, _) => action();
        menu.Items.Add(item);
    }

    Preferences prefs = new();
    readonly Dictionary<string, Library> libraries = [];
    readonly DispatcherTimer clockTimer = new() { Interval = TimeSpan.FromSeconds(1) };
    readonly DispatcherTimer toastTimer = new() { Interval = TimeSpan.FromSeconds(4) };
    readonly DispatcherTimer pendingSave = new() { Interval = TimeSpan.FromMilliseconds(450) };
    readonly CancellationTokenSource lifetime = new();
    readonly Dictionary<string, Button> navigation = [];
    List<Channel> channels = [], favourites = [], visible = [];
    List<MediaItem> films = [], series = [];
    Dictionary<string, Channel> channelMap = [];
    bool ready, closing, slim, updatingGroups;
    string view = "Guide";
    int ticks;
    Source? SourceFor(string id) => prefs.Sources.Find(s => s.Id == id);
    const string Favs = "@fav", Recents = "@recent";
    record Group(string Name, string Title, int Count, bool Pinned = false);

    string CurrentGroup => prefs.Group switch { Favs => "Favourites", Recents => "Recently watched", "" => "All channels", _ => prefs.Group };

    public Shell()
    {
        InitializeComponent();
        Workspace.IsEnabled = Nav.IsEnabled = Bell.IsEnabled = SearchButton.IsEnabled = Gear.IsEnabled = false;
        Width = Math.Min(Width, SystemParameters.WorkArea.Width - 40);
        Height = Math.Min(Height, SystemParameters.WorkArea.Height - 42);
        if (App.Smoke) { Width = 1366; Height = 830; ShowInTaskbar = false; ShowActivated = false; }
        TaskbarItemInfo = new TaskbarItemInfo();
        BindTaskbar();
        foreach (var (section, glyph) in new[] { ("Guide", "\uE8A9"), ("Films", "\uE8B2"), ("Series", "\uE7F4"), ("Offline", "\uE896") })
        {
            var b = ButtonFor(section, () => Navigate(section), "Flat");
            var line = Row();
            line.Children.Add(Icon(glyph));
            var title = new TextBlock { Text = section, Margin = new Thickness(8, 0, 0, 0) };
            line.Children.Add(title);
            b.Content = line;
            navigation[section] = b;
            Nav.Children.Add(b);
        }
        Header.MouseLeftButtonDown += (_, e) =>
        {
            if (e.ClickCount == 2) ToggleMax();
            else if (e.LeftButton == MouseButtonState.Pressed) DragMove();
        };
        Minimise.Click += (_, _) => WindowState = WindowState.Minimized;
        Maximise.Click += (_, _) => ToggleMax();
        Quit.Click += (_, _) => Close();
        StateChanged += (_, _) =>
        {
            Root.Margin = WindowState == WindowState.Maximized && (mode is DisplayMode.Normal or DisplayMode.Windowed) ? new Thickness(7) : default;
            Maximise.Content = WindowState == WindowState.Maximized ? "\uE923" : "\uE922";
        };
        AddSource.Click += (_, _) => EditSource();
        Gear.Click += (_, _) => Navigate("Settings");
        Shortcuts.Click += (_, _) => Help();
        SearchButton.Click += (_, _) => Search();
        Bell.Click += (_, _) => ShowReminders();
        EditFav.Click += (_, _) => ManageFavourites();
        OrganiseButton.Click += (_, _) => ManageFavourites();
        Now.Click += (_, _) => Jump(DateTimeOffset.Now);
        Prev.Click += (_, _) => Jump(anchor.AddDays(-1));
        Next.Click += (_, _) => Jump(anchor.AddDays(1));
        Today.Click += (_, _) => PickDate();
        Expand.Click += (_, _) => { slim = !slim; ResizeShell(); };
        Cover.MouseLeftButtonUp += (_, _) => ActivateListing();
        GroupQuery.TextChanged += (_, _) => ShowGroups();
        Groups.SelectionChanged += (_, _) =>
        {
            if (!updatingGroups && Groups.SelectedItem is Group g) SelectGroup(g.Name);
        };
        Groups.KeyDown += (_, e) => { if (e.Key is Key.Right or Key.Enter) { Guide.Focus(); e.Handled = true; } };
        BindGroupActions();
        Guide.SelectionChanged += ShowDetails;
        Guide.ZoomChanged += value =>
        {
            prefs.GuideZoom = value;
            pendingSave.Stop();
            pendingSave.Start();
        };
        Guide.Activated += ActivateListing;
        Guide.ActionsRequested += () => Actions(Guide, true);
        pendingSave.Tick += (_, _) => Save();
        toastTimer.Tick += (_, _) => { Notice.Visibility = Visibility.Collapsed; toastTimer.Stop(); };
        clockTimer.Tick += (_, _) => Tick();
        SizeChanged += (_, _) => ResizeShell();
        Loaded += async (_, _) => await Initialise();
        PreviewKeyDown += HandleKeys;
        BindPlayer();
    }

    void ToggleMax() => WindowState = WindowState == WindowState.Maximized ? WindowState.Normal : WindowState.Maximized;
    void ResizeShell()
    {
        if (mode != DisplayMode.Normal) return;
        var small = ActualWidth < 1140;
        LeftWidth.Width = new GridLength(slim || view != "Guide" ? 0 : small ? 184 : 216);
        Side.Visibility = slim || view != "Guide" ? Visibility.Collapsed : Visibility.Visible;
        SearchLabel.Visibility = small ? Visibility.Collapsed : Visibility.Visible;
        KeyHint.Visibility = small ? Visibility.Collapsed : Visibility.Visible;
        Clock.Visibility = ActualWidth < 1010 ? Visibility.Collapsed : Visibility.Visible;
        Hints.Visibility = small || view != "Guide" ? Visibility.Collapsed : Visibility.Visible;
        HeroHeight.Height = new GridLength(Math.Clamp(ActualHeight * .248, 151, 236));
        ScreenWidth.Width = new GridLength((HeroHeight.Height.Value - 18) * 16 / 9);
        Section.MaxWidth = Math.Clamp(ActualWidth - 840, 110, 360);
        Headline.FontSize = ActualHeight < 710 ? 22 : 29;
        Synopsis.Visibility = ActualHeight < 655 ? Visibility.Collapsed : Visibility.Visible;
        AlignPlayer();
    }
    void Toast(string text)
    {
        if (mode != DisplayMode.Normal && current != null) { Brief(text); return; }
        toastTimer.Stop();
        Message.Text = text;
        Notice.Visibility = Visibility.Visible;
        toastTimer.Start();
    }
    async Task Initialise()
    {
        Status.Text = "Opening your library…";
        try
        {
            prefs = await Task.Run(() => Storage.Load<Preferences>("profile"));
        }
        catch
        {
            MessageBox.Show("Windows couldn’t open your protected settings. Your saved files have been left intact.", "Telly Ho!");
            Close();
            return;
        }
        foreach (var src in prefs.Sources)
        {
            try { libraries[src.Id] = await Task.Run(() => Storage.Load<Library>(src.Id)); }
            catch { src.NeedsAttention = true; }
        }
        if (closing) return;
        ready = true;
        Workspace.IsEnabled = Nav.IsEnabled = Bell.IsEnabled = SearchButton.IsEnabled = Gear.IsEnabled = true;
        Guide.ZoomTo(prefs.GuideZoom);
        Video.Volume = prefs.Volume;
        videoVolume.Value = prefs.Volume;
        if (prefs.Sources.Count == 0) ForgetSourceState("demo");
        Rebuild();
        Navigate(InitialPage());
        RestoreRecordings();
        Tick();
        clockTimer.Start();
#if SMOKE_TESTS
        if (App.Smoke) { await RunSmoke(); return; }
#endif
        if (prefs.AutoPlay && activeRecording == null && channelMap.TryGetValue(prefs.Recent.FirstOrDefault() ?? "", out var c)) PlayChannel(c);
        await AutoUpdate();
    }
    void Save()
    {
        pendingSave.Stop();
        if (!ready) return;
        try { Storage.Save("profile", prefs); }
        catch { Toast("Windows couldn't save your changes. Check free disk space."); }
    }
    void Tick()
    {
        Clock.Text = DateTime.Now.ToString("HH:mm");
        ShowClockControls();
        if (ready && !closing) CheckRecordings();
        if (ticks++ % 30 != 0 || !ready) return;
        Guide.Tick();
        ShowDetails();
        CheckReminders();
        if (ticks > 1 && ticks % 3600 == 1) _ = AutoUpdate();
    }

    void Rebuild()
    {
        var data = libraries.Values;
        channels = data.SelectMany(l => l.Channels).ToList();
        channelMap = channels.DistinctBy(c => c.Id).ToDictionary(c => c.Id);
        films = data.SelectMany(l => l.Films).ToList();
        series = data.SelectMany(l => l.Series).ToList();
        favourites = LibraryState.Resolve(prefs.Favourites, channels);
        if (prefs.Group == Favs && favourites.Count == 0 || prefs.Group == Recents && !prefs.Recent.Any(channelMap.ContainsKey)
            || !prefs.Group.StartsWith('@') && prefs.Group != "" && !channels.Any(c => c.Group == prefs.Group))
            prefs.Group = "";
        groupList = channels.GroupBy(c => c.Group).Where(g => g.Key != "").Select(g => new Group(g.Key, g.Key, g.Count())).ToList();
        ShowGroups();
        Filter();
        RefreshStatus();
        Bell.Foreground = prefs.Reminders.Count > 0 ? Mint : White;
    }

    void RefreshStatus()
    {
        Status.Text = activeRecording is { } plan ? $"●  Recording   ·   {plan.Title}   ·   until {plan.End.LocalDateTime:HH:mm}" :
            job != "" ? job : transfer != "" ? transfer : prefs.Sources.Count == 0 ? "No providers connected" :
            $"{prefs.Sources.Count} connected    ·    {channels.Count:N0} channels    ·    {films.Count:N0} films    ·    {series.Count:N0} series" +
            (prefs.Sources.Any(s => s.NeedsAttention) ? "    ·    Check settings" : "");
    }

    string InitialPage() => prefs.Sources.Count == 0 && libraries.Count == 0 ? (prefs.Offline.Count > 0 ? "Offline" : "Welcome") :
        channels.Count == 0 && (films.Count != 0 || series.Count != 0) ? (films.Count > 0 ? "Films" : "Series") : "Guide";

    void Navigate(string section)
    {
        if (current != null && (!ReturnsToGuide || section != "Guide")) StopPlayback();
        if (mode != DisplayMode.Normal) Display(DisplayMode.Normal);
        if (section == "Guide" && prefs.Sources.Count == 0 && libraries.Count == 0) section = "Welcome";
        view = section;
        progressBar = null;
        progressText = null;
        foreach (var (name, button) in navigation) Highlight(button, name == section);
        Highlight(Gear, view == "Settings");
        bool grid = section == "Guide";
        Workspace.ColumnDefinitions[0].Width = grid ? new GridLength(216) : new GridLength(0);
        Page.Visibility = grid ? Visibility.Collapsed : Visibility.Visible;
        GuidePane.Visibility = grid ? Visibility.Visible : Visibility.Collapsed;
        Page.Children.Clear();
        ResizeShell();
        if (grid)
        {
            if (live != null && visible.Contains(live)) Guide.SelectChannel(live.Id);
            Guide.Focus();
        }
        else
        {
            Side.Visibility = Visibility.Collapsed;
            LeftWidth.Width = new GridLength(0);
            if (section == "Welcome") Welcome();
            else if (section == "Settings") Settings();
            else if (section == "Offline") Downloads();
            else Browse(section);
        }
    }

    List<Group> groupList = [];
    void ShowGroups()
    {
        updatingGroups = true;
        string q = GroupQuery.Text.Trim();
        Watermark.Visibility = q == "" ? Visibility.Visible : Visibility.Collapsed;
        var list = OrderedGroups().Where(g => g.Name.Contains(q, StringComparison.OrdinalIgnoreCase)).ToList();
        Groups.ItemsSource = list;
        Groups.SelectedItem = list.Find(g => g.Name == prefs.Group);
        if (Groups.SelectedItem != null) Groups.ScrollIntoView(Groups.SelectedItem);
        updatingGroups = false;
    }

    void SelectGroup(string name)
    {
        if (name == Favs && favourites.Count == 0) { ManageFavourites(); return; }
        prefs.Group = name;
        if (Groups.SelectedItem is not Group selected || selected.Name != name)
        {
            updatingGroups = true;
            Groups.SelectedItem = Groups.Items.Cast<Group>().FirstOrDefault(g => g.Name == name);
            updatingGroups = false;
        }
        Filter();
        pendingSave.Stop();
        pendingSave.Start();
    }

    void Filter()
    {
        IEnumerable<Channel> selection = prefs.Group switch
        {
            "" => channels,
            Favs => favourites,
            Recents => prefs.Recent.Where(channelMap.ContainsKey).Select(id => channelMap[id]),
            _ => channels.Where(c => c.Group == prefs.Group)
        };
        visible = selection.Where(c => !prefs.ReplayOnly || c.CatchupDays > 0).ToList();
        Guide.ShowFavouriteBadges = prefs.Group != Favs;
        OrganiseButton.Visibility = prefs.Group == Favs ? Visibility.Visible : Visibility.Collapsed;
        EditFav.Visibility = prefs.Group == Favs ? Visibility.Collapsed : Visibility.Visible;
        Guide.SetChannels(visible);
        if (visible.Count == 0) ShowDetails();
        Section.Text = CurrentGroup;
        Count.Text = visible.Count.ToString("N0");
        Filters.Children.Clear();
        void AddFilter(string title, string glyph, bool active, int count, Action action)
        {
            var line = new DockPanel();
            var icon = Icon(glyph); icon.Margin = new Thickness(0, 0, 9, 0);
            line.Children.Add(icon);
            var total = Label(count.ToString("N0"), 12, active ? Mint : Muted);
            DockPanel.SetDock(total, Dock.Right);
            line.Children.Add(total);
            line.Children.Add(new TextBlock { Text = title, TextTrimming = TextTrimming.CharacterEllipsis });
            var b = ButtonFor("", action, "Flat"); b.Content = line;
            b.HorizontalContentAlignment = HorizontalAlignment.Stretch;
            b.Margin = new Thickness(0, 1, 1, 1);
            b.Padding = new Thickness(8, 8, 8, 8);
            Highlight(b, active);
            Filters.Children.Add(b);
        }
        AddFilter("All channels", "\uE80A", prefs.Group == "", channels.Count, () => SelectGroup(""));
        AddFilter("Favourites", "\uEB51", prefs.Group == Favs, favourites.Count, () => SelectGroup(prefs.Group == Favs ? "" : Favs));
        AddFilter("Recent", "\uE81C", prefs.Group == Recents, prefs.Recent.Count(channelMap.ContainsKey), () => SelectGroup(prefs.Group == Recents ? "" : Recents));
        AddFilter("Catch-up", "\uE72C", prefs.ReplayOnly, selection.Count(c => c.CatchupDays > 0), () => { prefs.ReplayOnly = !prefs.ReplayOnly; Filter(); Save(); });
    }
}
