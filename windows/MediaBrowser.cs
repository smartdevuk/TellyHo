using System.Windows;
using System.Windows.Automation;
using System.Windows.Controls;
using System.Windows.Controls.Primitives;
using System.Windows.Input;
using System.Windows.Media;
using System.Windows.Threading;

namespace TellyHo;

public partial class Shell
{
    void Browse(string section)
    {
        const int pageSize = Providers.BrowsePageSize;
        bool shows = section == "Series";
        var catalogue = shows ? series : films;
        var sources = catalogue.Select(m => m.SourceId).Distinct().Select(SourceFor).OfType<Source>().ToList();
        var categories = catalogue.Select(m => m.Group).Where(g => g != "").Distinct().Order().ToArray();
        string category = "", source = "";
        bool continuing = false;
        int page = 0;
        CancellationTokenSource? pageRatings = null;
        var ordered = catalogue.OrderByDescending(m => m.Added).ToList();
        var results = ordered;
        var history = new Dictionary<string, Resume>();

        var content = new StackPanel();
        var scroll = new ScrollViewer
        {
            Content = content,
            VerticalScrollBarVisibility = ScrollBarVisibility.Auto,
            HorizontalScrollBarVisibility = ScrollBarVisibility.Disabled,
            PanningMode = PanningMode.VerticalOnly
        };
        Page.Children.Add(scroll);

        var banner = new Grid { ClipToBounds = true };
        var art = new Border
        {
            HorizontalAlignment = HorizontalAlignment.Right,
            IsHitTestVisible = false,
            OpacityMask = (Brush)FindResource("BackdropMask"),
            Background = new ImageBrush(Art.Local(shows ? "series" : "films"))
            {
                Stretch = Stretch.UniformToFill,
                Viewbox = new Rect(0, .04, 1, .7)
            }
        };
        banner.Children.Add(art);
        var heading = new StackPanel
        {
            VerticalAlignment = VerticalAlignment.Center,
            HorizontalAlignment = HorizontalAlignment.Left,
            Margin = new Thickness(32, 0, 0, 0)
        };
        heading.Children.Add(Label("ON DEMAND", 12, Mint, true));
        var titleLine = Row();
        var title = Label(section, 44, White, true);
        title.FontWeight = FontWeights.Bold;
        titleLine.Children.Add(title);
        var count = Label("", 15, Muted);
        count.Margin = new Thickness(16, 15, 0, 0);
        titleLine.Children.Add(count);
        heading.Children.Add(titleLine);
        var search = new Grid { Width = 370, Margin = new Thickness(0, 17, 0, 0) };
        var query = new TextBox { Padding = new Thickness(38, 10, 36, 10), FontSize = 15 };
        var prompt = Label("Search " + section.ToLowerInvariant(), 15, Muted);
        AutomationProperties.SetName(query, prompt.Text);
        prompt.IsHitTestVisible = false;
        prompt.Margin = new Thickness(39, 0, 0, 0);
        var magnifier = Icon("\uE721");
        magnifier.Foreground = Muted;
        magnifier.IsHitTestVisible = false;
        magnifier.Margin = new Thickness(13, 0, 0, 0);
        var clear = ButtonFor("\uE711", () => { query.Clear(); query.Focus(); }, "Glyph", "Clear search");
        clear.HorizontalAlignment = HorizontalAlignment.Right;
        clear.Visibility = Visibility.Collapsed;
        search.Children.Add(query);
        search.Children.Add(prompt);
        search.Children.Add(magnifier);
        search.Children.Add(clear);
        heading.Children.Add(search);
        banner.Children.Add(heading);
        content.Children.Add(banner);

        var toolbar = new DockPanel { Margin = new Thickness(28, 0, 22, 14) };
        var filters = Row();
        DockPanel.SetDock(filters, Dock.Right);
        toolbar.Children.Add(filters);
        var tabs = Row();
        toolbar.Children.Add(tabs);
        content.Children.Add(toolbar);
        var posters = new UniformGrid { Margin = new Thickness(21, 0, 21, 0) };
        content.Children.Add(posters);
        var bottom = new StackPanel { HorizontalAlignment = HorizontalAlignment.Center, Margin = new Thickness(0, 12, 0, 32) };
        content.Children.Add(bottom);

        void ResizeGallery()
        {
            var width = scroll.ActualWidth;
            banner.Height = Math.Clamp(scroll.ActualHeight * .35, 172, 318);
            art.Width = width * .59;
            posters.Columns = catalogue.Count == 6 ? 6 : Math.Max(4, (int)((width - 42) / 193));
        }
        scroll.SizeChanged += (_, _) => ResizeGallery();
        ResizeGallery();

        var resume = new Button { Content = "Continue watching", Style = (Style)FindResource("Flat") };
        var sort = MediaChoice(tabs, "Sort titles", ["Recently added", "Title A–Z", "Release year"], index =>
        {
            continuing = false;
            ordered = index switch
            {
                1 => catalogue.OrderBy(m => m.Title, StringComparer.CurrentCultureIgnoreCase).ToList(),
                2 => catalogue.OrderByDescending(m => int.TryParse(m.Year, out var year) ? year : 0).ToList(),
                _ => catalogue.OrderByDescending(m => m.Added).ToList()
            };
            FilterTitles();
        });
        sort.Background = Brushes.Transparent;
        sort.FontSize = 18;
        sort.MaxWidth = 208;
        sort.Padding = new Thickness(4, 5, 9, 5);
        resume.Click += (_, _) => { continuing = !continuing; FilterTitles(); };
        tabs.Children.Add(resume);
        if (sources.Count > 1)
        {
            MediaChoice(filters, "Filter by provider", ["All providers", .. sources.Select(s => s.Name)],
                index => { source = index == 0 ? "" : sources[index - 1].Id; FilterTitles(); });
        }
        if (categories.Length > 0)
        {
            MediaChoice(filters, "Filter by genre or category", ["All categories", .. categories],
                index => { category = index == 0 ? "" : categories[index - 1]; FilterTitles(); });
        }

        void ReadHistory()
        {
            history = prefs.History.Where(h => h.Item.Kind == (shows ? "episode" : "film") && h.Position > 0
                    && (h.Duration <= 0 || h.Position < h.Duration))
                .OrderByDescending(h => h.When).DistinctBy(h => shows ? h.Item.ParentId : h.Item.Id)
                .ToDictionary(h => shows ? h.Item.ParentId : h.Item.Id);
            bool any = history.Count > 0 && catalogue.Any(m => history.ContainsKey(m.Id));
            resume.Visibility = any ? Visibility.Visible : Visibility.Collapsed;
            if (!any) continuing = false;
        }

        void FilterTitles(int requestedPage = 0)
        {
            string term = query.Text.Trim();
            IEnumerable<MediaItem> matching = ordered;
            if (category != "") matching = matching.Where(m => m.Group == category);
            if (source != "") matching = matching.Where(m => m.SourceId == source);
            if (term != "") matching = matching.Where(m => m.Title.Contains(term, StringComparison.OrdinalIgnoreCase));
            if (continuing)
            {
                matching = matching.Where(m => history.ContainsKey(m.Id)).OrderByDescending(m => history[m.Id].When);
            }
            results = matching as List<MediaItem> ?? matching.ToList();
            Highlight(resume, continuing);
            count.Text = results.Count == 1 ? "1 title" : $"{results.Count:N0} titles";
            ShowPage(Math.Min(requestedPage, Math.Max(0, results.Count - 1) / pageSize));
        }

        void ShowPage(int index)
        {
            pageRatings?.Cancel();
            page = index;
            posters.Children.Clear();
            bottom.Children.Clear();
            scroll.ScrollToTop();
            var missing = new Dictionary<MediaItem, Action>();
            foreach (var item in results.Skip(page * pageSize).Take(pageSize))
            {
                posters.Children.Add(MediaTile(item, history.GetValueOrDefault(item.Id), missing));
            }
            if (missing.Count > 0) _ = LoadRatings(missing);
            if (results.Count == 0)
            {
                bool empty = catalogue.Count == 0;
                var message = Label(empty ? $"No {section.ToLowerInvariant()} in your library" : "No matching titles", 20, White, true);
                message.Margin = new Thickness(0, 24, 0, 16);
                bottom.Children.Add(message);
                var action = ButtonFor(empty ? "Add provider" : "Clear filters", () =>
                {
                    if (empty) EditSource();
                    else Navigate(section);
                });
                action.HorizontalAlignment = HorizontalAlignment.Center;
                bottom.Children.Add(action);
            }
            if (results.Count > pageSize)
            {
                int pages = (results.Count + pageSize - 1) / pageSize;
                var pager = Row();
                var previous = ButtonFor("Previous", () => ShowPage(page - 1));
                var next = ButtonFor("Next", () => ShowPage(page + 1));
                previous.IsEnabled = page > 0;
                next.IsEnabled = page + 1 < pages;
                var number = Label($"{page + 1:N0}  /  {pages:N0}", 14, Muted);
                number.Margin = new Thickness(14, 0, 20, 0);
                pager.Children.Add(previous);
                pager.Children.Add(number);
                pager.Children.Add(next);
                bottom.Children.Add(pager);
            }
        }

        async Task LoadRatings(Dictionary<MediaItem, Action> missing)
        {
            using var request = CancellationTokenSource.CreateLinkedTokenSource(lifetime.Token);
            pageRatings = request;
            try
            {
                // Search, category changes and paging can all replace these cards in quick succession.
                await Task.Delay(250, request.Token);
                foreach (var group in missing.Keys.GroupBy(item => item.SourceId))
                {
                    if (SourceFor(group.Key) is not { Kind: "Plex" } server) continue;
                    using var timeout = CancellationTokenSource.CreateLinkedTokenSource(request.Token);
                    timeout.CancelAfter(TimeSpan.FromSeconds(8));
                    try
                    {
                        var scores = await Providers.PlexRatingsAsync(server, group, timeout.Token);
                        if (request.IsCancellationRequested) return;
                        if (server != SourceFor(group.Key)) continue;
                        foreach (var (item, score) in scores)
                        {
                            item.CheckedPlexRatings = true;
                            if (score == 0) continue;
                            item.ImdbRating = score;
                            missing[item]();
                        }
                    }
                    catch (ProviderException) { /* Optional metadata. Keep the original catalogue. */ }
                    catch (OperationCanceledException) when (!request.IsCancellationRequested) { }
                }
            }
            catch (OperationCanceledException) when (request.IsCancellationRequested) { }
            finally { if (pageRatings == request) pageRatings = null; }
        }

        var typing = new DispatcherTimer { Interval = TimeSpan.FromMilliseconds(170) };
        typing.Tick += (_, _) => { typing.Stop(); FilterTitles(); };
        query.TextChanged += (_, _) =>
        {
            prompt.Visibility = query.Text.Length == 0 ? Visibility.Visible : Visibility.Collapsed;
            clear.Visibility = query.Text.Length > 0 ? Visibility.Visible : Visibility.Collapsed;
            typing.Stop();
            typing.Start();
        };
        scroll.Unloaded += (_, _) => { typing.Stop(); pageRatings?.Cancel(); };
        scroll.IsVisibleChanged += (_, _) =>
        {
            if (!scroll.IsVisible || current != null || view != section) return;
            double offset = scroll.VerticalOffset;
            ReadHistory();
            FilterTitles(page);
            scroll.ScrollToVerticalOffset(offset);
        };
        ReadHistory();
        FilterTitles();
    }

    Button MediaChoice(Panel row, string hint, string[] options, Action<int> selected, int initial = 0)
    {
        var label = new TextBlock { Text = options[initial], TextTrimming = TextTrimming.CharacterEllipsis };
        var line = new DockPanel();
        var arrow = Icon("\uE70D", 10);
        arrow.Margin = new Thickness(12, 1, 0, 0);
        DockPanel.SetDock(arrow, Dock.Right);
        line.Children.Add(arrow);
        line.Children.Add(label);
        var button = new Button { Content = line, ToolTip = hint, Margin = new Thickness(0, 0, 8, 0), MaxWidth = 176 };
        AutomationProperties.SetName(button, hint);
        button.Click += (_, _) =>
        {
            var menu = Menu(button);
            for (int i = 0; i < options.Length; i++)
            {
                int index = i;
                Option(menu, options[i], () =>
                {
                    label.Text = options[index];
                    selected(index);
                });
            }
            menu.IsOpen = true;
        };
        row.Children.Add(button);
        return button;
    }

    Button MediaTile(MediaItem item, Resume? progress, Dictionary<MediaItem, Action>? missing = null)
    {
        var button = ButtonFor("", () => OpenMedia(item), "Flat", item.Title);
        AutomationProperties.SetName(button, item.Title);
        button.HorizontalContentAlignment = HorizontalAlignment.Stretch;
        button.Padding = new Thickness(8);
        button.Margin = new Thickness(2, 0, 2, 12);
        var stack = new StackPanel();
        var poster = MediaPoster(item, progress);
        button.SizeChanged += (_, _) => poster.Height = Math.Clamp((button.ActualWidth - 18) * 1.45, 155, 470);
        stack.Children.Add(poster);
        var title = Label(item.Title, 16, White, true);
        title.Margin = new Thickness(0, 10, 0, 3);
        stack.Children.Add(title);
        string line = progress?.Item is { Kind: "episode" } episode ? $"S{episode.Season:D2}  E{episode.Episode:D2}" :
            string.Join("   ·   ", new[] { item.Year, item.Group }.Where(s => s != ""));
        var metadata = new DockPanel();
        var provider = SourceFor(item.SourceId)?.Kind;
        var rating = Label("", 13, Muted, true);
        DockPanel.SetDock(rating, Dock.Right);
        metadata.Children.Add(rating);
        metadata.Children.Add(Label(line, 13, Muted));
        stack.Children.Add(metadata);
        void ShowRating()
        {
            rating.Text = item.RatingLabel(provider);
            rating.Visibility = rating.Text.Length == 0 ? Visibility.Collapsed : Visibility.Visible;
            rating.Margin = new Thickness(6, 0, 0, 0);
            rating.Foreground = item.ImdbRating == 0 ? Muted : Brushes.Gold;
            rating.ToolTip = rating.Text + " / 10";
            AutomationProperties.SetHelpText(button, rating.Text);
        }
        ShowRating();
        if (missing != null && provider == "Plex" && item.ImdbRating == 0 && !item.CheckedPlexRatings)
            missing[item] = ShowRating;
        button.Content = stack;
        button.MouseEnter += (_, _) => title.Foreground = Mint;
        button.MouseLeave += (_, _) => title.Foreground = White;
        return button;
    }

    Grid MediaPoster(MediaItem item, Resume? progress)
    {
        var frame = new Grid { Height = 240 };
        var placeholder = Icon(item.Kind == "series" ? "\uE7F4" : "\uE8B2", 36);
        placeholder.HorizontalAlignment = HorizontalAlignment.Center;
        placeholder.Foreground = Muted;
        var art = new Border { Background = PanelBg, CornerRadius = new CornerRadius(8), Child = placeholder };
        frame.Children.Add(art);
        void Apply(ImageSource? image)
        {
            if (image == null) return;
            art.Child = null;
            art.Background = new ImageBrush(image)
            {
                Stretch = Stretch.UniformToFill,
                AlignmentX = item.Poster.StartsWith("art:") && item.Poster != "art:preview" ? AlignmentX.Right : AlignmentX.Center
            };
        }
        Apply(Art.Get(item.Poster, 420, () => Apply(Art.Get(item.Poster, 420))));
        if (SourceFor(item.SourceId) is { } provider)
        {
            frame.Children.Add(new Border
            {
                Background = BrushOf("#DC09121E"),
                CornerRadius = new CornerRadius(4),
                Margin = new Thickness(9),
                Padding = new Thickness(7, 3, 7, 3),
                HorizontalAlignment = HorizontalAlignment.Left,
                VerticalAlignment = VerticalAlignment.Top,
                ToolTip = provider.Name,
                Child = Label(provider.Kind == "Plex" ? "PLEX" : "IPTV", 11, provider.Kind == "Plex" ? Brushes.Gold : Mint, true)
            });
        }
        if (progress is { Duration: > 0 })
        {
            var bar = new Grid
            {
                Height = 4,
                Background = BrushOf("#BA394654"),
                VerticalAlignment = VerticalAlignment.Bottom,
                Margin = new Thickness(6, 0, 6, 4)
            };
            double part = Math.Clamp((double)progress.Position / progress.Duration, 0, 1);
            bar.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(part, GridUnitType.Star) });
            bar.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(1 - part, GridUnitType.Star) });
            bar.Children.Add(new Border { Background = Mint });
            frame.Children.Add(bar);
        }
        return frame;
    }

    void OpenMedia(MediaItem item)
    {
        bool show = item.Kind == "series";
        var provider = SourceFor(item.SourceId);
        var progress = prefs.History.Where(h => h.Position > 0 && (h.Duration <= 0 || h.Position < h.Duration)
            && (show ? h.Item.ParentId == item.Id : h.Item.Id == item.Id)).OrderByDescending(h => h.When).FirstOrDefault();
        var dialog = Dialog(item.Title, 820, show ? 610 : 480, out var body);
        dialog.MinWidth = Math.Min(670, dialog.Width);
        dialog.MinHeight = Math.Min(show ? 480 : 425, dialog.Height);
        body.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(222) });
        body.ColumnDefinitions.Add(new ColumnDefinition());
        var poster = MediaPoster(item, progress);
        poster.Height = 328;
        poster.VerticalAlignment = VerticalAlignment.Top;
        body.Children.Add(poster);
        var detail = new DockPanel { Margin = new Thickness(24, 0, 0, 0) };
        Grid.SetColumn(detail, 1);
        body.Children.Add(detail);
        var metadata = new StackPanel();
        DockPanel.SetDock(metadata, Dock.Top);
        detail.Children.Add(metadata);
        metadata.Children.Add(Label(provider?.Name ?? "Library", 14, Mint, true));
        string rating = item.RatingLabel(provider?.Kind);
        if (rating == "" && item.Rating is not ("" or "0")) rating = "★ " + item.Rating;
        var info = new[] { item.Year, item.Group, rating };
        var summary = Text(string.Join("    ·    ", info.Where(value => value != "")), 15, White);
        summary.MaxHeight = 42;
        metadata.Children.Add(summary);

        MediaItem? selected = show ? null : item;
        List<MediaItem> available = [];
        bool save = false;
        bool season = false;
        void Choose(bool download)
        {
            if (selected == null) return;
            save = download;
            dialog.DialogResult = true;
        }
        var actions = new WrapPanel();
        actions.Margin = new Thickness(0, 16, 0, 0);
        DockPanel.SetDock(actions, Dock.Bottom);
        detail.Children.Add(actions);
        var play = ButtonFor("Play", () => Choose(false), "Primary");
        play.MinWidth = 100;
        actions.Children.Add(play);
        var offline = ButtonFor("Save offline", () => Choose(true));
        var batch = ButtonFor("Save season", () => { season = true; Choose(true); }, "Flat", "Queue all unsaved episodes in this season");
        if (provider?.Kind is "Xtream" or "M3U" or "Plex" && item.Kind is "film" or "episode" or "series")
        {
            actions.Children.Add(offline);
            if (show)
            {
                actions.Children.Add(batch);
                NameScope.SetNameScope(dialog, new NameScope());
                dialog.RegisterName("SaveSeason", batch);
            }
        }
        void SelectItem(MediaItem? value)
        {
            selected = value;
            actions.IsEnabled = selected != null;
            bool queued = selected != null && InQueue(selected);
            offline.Content = queued ? "Queued" : selected != null && SavedCopy(selected) != null ? "Play offline" : "Save offline";
            offline.IsEnabled = !queued;
            var resume = prefs.History.Find(h => h.Item.Id == selected?.Id);
            play.Content = resume != null ? "Resume at " + Stamp(resume.Position) :
                show ? "Play episode" : "Play film";
        }
        SelectItem(selected);

        var synopsis = Text(item.Description, 15, White);
        synopsis.LineHeight = 23;
        var description = new ScrollViewer { Content = synopsis, VerticalScrollBarVisibility = ScrollBarVisibility.Auto };
        using var cancel = CancellationTokenSource.CreateLinkedTokenSource(lifetime.Token);
        dialog.Closed += (_, _) => cancel.Cancel();
        if (show)
        {
            description.MaxHeight = 90;
            metadata.Children.Add(description);
            var episodes = new Grid();
            detail.Children.Add(episodes);
            dialog.Loaded += async (_, _) => await ShowEpisodes();
            async Task ShowEpisodes()
            {
                episodes.Children.Clear();
                episodes.Children.Add(Text("Loading episodes…"));
                try
                {
                    List<MediaItem> items = provider != null ? await Providers.EpisodesAsync(provider, item, cancel.Token) : [];
                    if (cancel.IsCancellationRequested) return;
                    available = items;
                    episodes.Children.Clear();
                    if (items.Count == 0)
                        episodes.Children.Add(Text("No episodes are available from this provider."));
                    else
                        episodes.Children.Add(EpisodePicker(items, progress, SelectItem, () => Choose(false)));
                }
                catch (OperationCanceledException) when (cancel.IsCancellationRequested) { }
                catch (Exception ex)
                {
                    if (cancel.IsCancellationRequested) return;
                    var error = new StackPanel { VerticalAlignment = VerticalAlignment.Center };
                    error.Children.Add(Text(ex is ProviderException ? ex.Message : "Unable to load the episode list."));
                    var retry = ButtonFor("Try again", () => _ = ShowEpisodes());
                    retry.HorizontalAlignment = HorizontalAlignment.Left;
                    error.Children.Add(retry);
                    episodes.Children.Clear();
                    episodes.Children.Add(error);
                }
            }
        }
        else
        {
            if (item.Description == "") synopsis.Text = "No synopsis available.";
            detail.Children.Add(description);
        }
        if (dialog.ShowDialog() == true && selected != null)
        {
            if (season) QueueDownloads(available.Where(episode => episode.Season == selected.Season).OrderBy(episode => episode.Episode),
                item.Title, item.Poster, confirmSeason: true);
            else if (save && SavedCopy(selected) is { } local) PlaySaved(local);
            else if (save) QueueDownloads([selected], show ? item.Title : "", item.Poster);
            else PlayMedia(selected);
        }
    }

    sealed record EpisodeLine(MediaItem Item, string Title)
    {
        public override string ToString() => Title;
    }

    DockPanel EpisodePicker(List<MediaItem> episodes, Resume? progress, Action<MediaItem?> select, Action play)
    {
        var group = episodes.ToLookup(e => e.Season);
        var seasons = group.Select(g => g.Key).Order().ToArray();
        var panel = new DockPanel();
        var controls = Row();
        controls.Margin = new Thickness(0, 10, 0, 6);
        DockPanel.SetDock(controls, Dock.Top);
        panel.Children.Add(controls);
        var list = new ListBox();
        AutomationProperties.SetName(list, "Episodes");
        panel.Children.Add(list);
        list.SelectionChanged += (_, _) => select((list.SelectedItem as EpisodeLine)?.Item);
        list.MouseDoubleClick += (_, e) =>
        {
            if (ItemsControl.ContainerFromElement(list, (DependencyObject)e.OriginalSource) is ListBoxItem) play();
        };
        list.KeyDown += (_, e) =>
        {
            if (e.Key == Key.Enter) { e.Handled = true; play(); }
        };
        static string Season(int number) => number == 0 ? "Specials" : $"Season {number}";
        int first = episodes.Find(e => e.Id == progress?.Item.Id)?.Season ?? seasons.FirstOrDefault(s => s > 0);
        var count = Label("", 13, Muted);
        if (seasons.Length > 1)
        {
            MediaChoice(controls, "Choose season", seasons.Select(Season).ToArray(),
                index => LoadSeason(seasons[index]), Array.IndexOf(seasons, first));
        }
        else
        {
            controls.Children.Add(Label(Season(first) + "     ", 16, White, true));
        }
        controls.Children.Add(count);
        void LoadSeason(int number)
        {
            var rows = group[number].Select(e => new EpisodeLine(e, $"{e.Episode:D2}     {e.Title}")).ToList();
            count.Text = rows.Count == 1 ? "1 episode" : $"{rows.Count:N0} episodes";
            list.ItemsSource = rows;
            list.SelectedItem = rows.Find(row => row.Item.Id == progress?.Item.Id) ?? rows[0];
            list.ScrollIntoView(list.SelectedItem);
        }
        LoadSeason(first);
        return panel;
    }
}
