using System.ComponentModel;
using System.Globalization;
using System.Windows;
using System.Windows.Automation;
using System.Windows.Controls;
using System.Windows.Input;
using System.Windows.Media;

namespace TellyHo;

public partial class Shell
{
    sealed class OrganiseStation(Favourite channel, string subtitle, string? logo) : INotifyPropertyChanged
    {
        public Favourite Channel => channel;
        public bool Unavailable => logo == null;
        public string Subtitle => Unavailable ? $"Unavailable   ·   {subtitle}" : subtitle;
        public string Caption => $"{channel.Name}   ·   {Subtitle}";
        public string Initials
        {
            get
            {
                var words = channel.Name.Split(' ', 3, StringSplitOptions.RemoveEmptyEntries);
                return (words.Length > 1
                    ? StringInfo.GetNextTextElement(words[0]) + StringInfo.GetNextTextElement(words[1])
                    : string.Concat(channel.Name.EnumerateRunes().Take(3))).ToUpperInvariant();
            }
        }

        public ImageSource? Logo => logo == null ? null : Art.Get(logo, 96, () => Changed(nameof(Logo)));
        public bool Saved
        {
            get;
            set
            {
                if (value == field) return;
                field = value;
                Changed(nameof(Saved));
            }
        }

        public event PropertyChangedEventHandler? PropertyChanged;
        void Changed(string name) => PropertyChanged?.Invoke(this, new PropertyChangedEventArgs(name));
    }

    sealed record OrganiseSlot(OrganiseStation Station, int Index)
    {
        public int Number => Index + 1;
        public string Caption => $"{Number}   ·   {Station.Caption}";
    }

    Grid OrganiseSearchBox(TextBox box, string placeholder, ListBox results)
    {
        AutomationProperties.SetName(box, placeholder);
        box.Padding = new Thickness(33, 8, 35, 8);
        var field = new Grid();
        var lens = Icon("\uE721", 14);
        lens.Margin = new Thickness(11, 0, 0, 0);
        lens.Foreground = Muted;
        lens.IsHitTestVisible = false;
        var prompt = Label(placeholder, 14, Muted);
        prompt.Margin = new Thickness(34, 0, 0, 0);
        prompt.IsHitTestVisible = false;
        var clear = ButtonFor("\uE8BB", () => { box.Clear(); box.Focus(); }, "Glyph", "Clear search");
        clear.HorizontalAlignment = HorizontalAlignment.Right;
        clear.Visibility = Visibility.Collapsed;
        clear.FontSize = 12;
        clear.Margin = default;
        AutomationProperties.SetName(clear, "Clear search");
        field.Children.Add(box);
        field.Children.Add(lens);
        field.Children.Add(prompt);
        field.Children.Add(clear);
        box.TextChanged += (_, _) =>
        {
            prompt.Visibility = box.Text.Length == 0 ? Visibility.Visible : Visibility.Collapsed;
            clear.Visibility = box.Text.Length == 0 ? Visibility.Collapsed : Visibility.Visible;
        };
        box.PreviewKeyDown += (_, e) =>
        {
            if (e.Key is not (Key.Down or Key.Enter)) return;
            e.Handled = true;
            SelectRow(results, 0, true);
        };
        return field;
    }

    static TextBlock OrganisePane(Grid host, int column, string title, TextBlock count, ListBox list, StackPanel actions)
    {
        var panel = new DockPanel();
        var frame = new Border
        {
            Child = panel,
            Padding = new Thickness(6, 0, 6, 7),
            CornerRadius = new CornerRadius(10),
            Background = BrushOf("#101922"),
            BorderBrush = BrushOf(column == 2 ? "#315450" : "#253443"),
            BorderThickness = new Thickness(1),
            Margin = new Thickness(0, 0, column == 2 ? 0 : 12, 0)
        };
        Grid.SetRow(frame, 1);
        Grid.SetColumn(frame, column);
        host.Children.Add(frame);
        var heading = new DockPanel { Height = 42, Margin = new Thickness(9, 0, 9, 0) };
        DockPanel.SetDock(heading, Dock.Top);
        DockPanel.SetDock(count, Dock.Right);
        heading.Children.Add(count);
        if (column == 2)
        {
            var heart = Icon("\uEB52", 15);
            heart.Foreground = Mint;
            heart.Margin = new Thickness(0, 0, 8, 0);
            heading.Children.Add(heart);
        }
        heading.Children.Add(Label(title, 16, Mint, true));
        panel.Children.Add(heading);
        actions.Margin = new Thickness(2, 9, 0, 0);
        DockPanel.SetDock(actions, Dock.Bottom);
        panel.Children.Add(actions);
        var area = new Grid();
        list.Padding = new Thickness(0);
        list.Background = Brushes.Transparent;
        area.Children.Add(list);
        var empty = Label("", 14, Muted);
        empty.IsHitTestVisible = false;
        empty.TextWrapping = TextWrapping.Wrap;
        empty.TextAlignment = TextAlignment.Center;
        empty.Margin = new Thickness(14);
        area.Children.Add(empty);
        panel.Children.Add(area);
        return empty;
    }

    void ManageFavourites()
    {
        var dialog = Dialog("Organise favourites", 1120, 715, out var body);
        dialog.MinWidth = Math.Min(dialog.Width, 860);
        dialog.MinHeight = Math.Min(dialog.Height, 445);
        dialog.UseLayoutRounding = true;
        NameScope.SetNameScope(dialog, new NameScope());
        var templates = new ResourceDictionary { Source = new Uri("/OrganiseTemplates.xaml", UriKind.Relative) };
        var groups = GuideList("Channel groups", false, Groups.ItemTemplate, "Title");
        var available = GuideList("Channels in this group", true, (DataTemplate)templates["Channel"]);
        var ordered = GuideList("Favourites in guide order", true, (DataTemplate)templates["Favourite"]);
        var search = new TextBox();
        var find = new TextBox();
        var position = new TextBox
        {
            Width = 56, MaxLength = 7, TextAlignment = TextAlignment.Center,
            Padding = new Thickness(4, 7, 4, 7), Margin = new Thickness(5, 0, 5, 0),
            ToolTip = "Move the selection to this guide position"
        };
        AutomationProperties.SetName(position, "New position");
        var groupCount = Label("", 13, Muted);
        var channelCount = Label("", 13, Muted);
        var favouriteCount = Label("", 13, Muted);
        var hint = Label("Ctrl or Shift to select multiple channels    ·    Double-click to add or remove", 13, Muted);
        var layout = new DockPanel();
        body.Children.Add(layout);
        var instructions = Label("Drag a group or channels into Favourites. Drag favourites to change their order.", 14, Muted);
        instructions.Margin = new Thickness(0, 0, 0, 13);
        DockPanel.SetDock(instructions, Dock.Top);
        layout.Children.Add(instructions);
        var footer = new DockPanel { Margin = new Thickness(0, 16, 0, 0) };
        DockPanel.SetDock(footer, Dock.Bottom);
        layout.Children.Add(footer);
        var save = ButtonFor("Save favourites", () => dialog.DialogResult = true, "Primary", "Save favourites (Ctrl+S)");
        save.Margin = default;
        var cancel = ButtonFor("Cancel", dialog.Close, "Flat");
        DockPanel.SetDock(save, Dock.Right);
        DockPanel.SetDock(cancel, Dock.Right);
        footer.Children.Add(save);
        footer.Children.Add(cancel);
        footer.Children.Add(hint);

        var panes = new Grid();
        panes.RowDefinitions.Add(new RowDefinition { Height = new GridLength(50) });
        panes.RowDefinitions.Add(new RowDefinition());
        foreach (var weight in new[] { 26, 36, 38 })
            panes.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(weight, GridUnitType.Star) });
        layout.Children.Add(panes);
        var field = OrganiseSearchBox(search, "Search groups, channels or providers", available);
        Grid.SetColumnSpan(field, 2);
        field.Margin = new Thickness(0, 0, 12, 12);
        panes.Children.Add(field);
        var filter = OrganiseSearchBox(find, "Filter favourites", ordered);
        Grid.SetColumn(filter, 2);
        filter.Margin = new Thickness(0, 0, 0, 12);
        panes.Children.Add(filter);
        var groupActions = Row();
        var channelActions = Row();
        var orderActions = Row();
        OrganisePane(panes, 0, "Groups", groupCount, groups, groupActions);
        var noChannels = OrganisePane(panes, 1, "Channels", channelCount, available, channelActions);
        var noFavourites = OrganisePane(panes, 2, "Favourites", favouriteCount, ordered, orderActions);
        var order = new OrganiseOrder(prefs.Favourites);
        var addGroup = new Button { Content = "Add group" };
        var add = new Button { Content = "Add selected", Margin = new Thickness(0, 0, 6, 0) };
        var selectAll = ButtonFor("Select all", available.SelectAll, "Flat");
        var move = new Button { Content = "Move", ToolTip = "Move to position (Enter)", Margin = new Thickness(0, 0, 6, 0) };
        var remove = new Button { Content = "Remove", Style = (Style)FindResource("Flat"), ToolTip = "Remove selected favourites (Delete)" };
        groupActions.Children.Add(addGroup);
        channelActions.Children.Add(add);
        channelActions.Children.Add(selectAll);
        orderActions.Children.Add(Label("Position", 13, Muted));
        orderActions.Children.Add(position);
        orderActions.Children.Add(move);
        orderActions.Children.Add(remove);
        foreach (var (name, control) in new Dictionary<string, Control>
        {
            ["Groups"] = groups, ["Channels"] = available, ["Favourites"] = ordered,
            ["Search"] = search, ["Find"] = find, ["Position"] = position, ["Move"] = move,
            ["AddGroup"] = addGroup, ["Add"] = add, ["Remove"] = remove, ["Save"] = save
        })
            dialog.RegisterName("Organise" + name, control);

        OrganiseStation Station(Favourite channel, string? logo)
        {
            var provider = SourceFor(channel.Source)?.Name;
            string subtitle = channel.Group.Length == 0 ? provider ?? "Live TV"
                : provider == null ? channel.Group : $"{channel.Group}   ·   {provider}";
            return new OrganiseStation(channel, subtitle, logo);
        }
        var catalogue = channelMap.Values.Select(c => Station(Favourite.From(c), c.Logo)).ToList();
        var known = catalogue.ToDictionary(s => s.Channel);
        var groupOrder = OrderedGroups();
        List<OrganiseStation> matches = [];
        List<OrganiseStation> shown = [];
        List<OrganiseSlot> slots = [];
        HashSet<int> SelectedSlots() => ordered.SelectedItems.Cast<OrganiseSlot>().Select(s => s.Index).ToHashSet();

        void RefreshGroups(string group)
        {
            var terms = search.Text.Split(' ', StringSplitOptions.RemoveEmptyEntries);
            matches = terms.Length == 0 ? catalogue : catalogue.Where(s =>
                terms.All(t => s.Caption.Contains(t, StringComparison.OrdinalIgnoreCase))).ToList();
            var counts = matches.CountBy(s => s.Channel.Group).ToDictionary();
            List<Group> rows = [new("", "All channels", matches.Count)];
            rows.AddRange(groupOrder.Where(g => counts.ContainsKey(g.Name)).Select(g => g with { Count = counts[g.Name] }));
            groupCount.Text = (rows.Count - 1).ToString("N0");
            groups.ItemsSource = rows;
            SelectRow(groups, rows.FindIndex(g => g.Name == group));
        }

        void RefreshChannels()
        {
            if (groups.SelectedItem is not Group group) return;
            shown = group.Name == "" ? matches : matches.Where(s => s.Channel.Group == group.Name).ToList();
            available.ItemsSource = shown;
            channelCount.Text = shown.Count.ToString("N0");
            noChannels.Text = catalogue.Count == 0 ? "No channels available" : "No matching channels";
            noChannels.Visibility = shown.Count == 0 ? Visibility.Visible : Visibility.Collapsed;
            selectAll.IsEnabled = shown.Count != 0;
            UpdateAdd();
        }

        void UpdateAdd()
        {
            var selected = available.SelectedItems.Cast<OrganiseStation>();
            add.IsEnabled = available.SelectedItems.Count > 0;
            add.Content = add.IsEnabled && selected.All(s => s.Saved) ? "Remove selected" : "Add selected";
            bool realGroup = groups.SelectedItem is Group { Name.Length: > 0 };
            int count = realGroup ? shown.Count(s => !s.Saved) : 0;
            addGroup.IsEnabled = count > 0;
            string action = search.Text.Trim().Length == 0 ? "Add group" : "Add matches";
            addGroup.Content = count > 0 ? $"{action} ({count:N0})" : realGroup ? "Group added" : "Add group";
            addGroup.ToolTip = "Add all matching channels in the selected group, skipping existing favourites";
        }

        void ShowOrder(int index, bool focus = false, int length = 1)
        {
            string query = find.Text.Trim();
            slots = [];
            for (int i = 0; i < order.Entries.Count; i++)
            {
                var channel = order.Entries[i];
                var station = known.GetValueOrDefault(channel) ?? Station(channel, null);
                if (query.Length == 0 || station.Caption.Contains(query, StringComparison.OrdinalIgnoreCase))
                    slots.Add(new OrganiseSlot(station, i));
            }
            ordered.ItemsSource = slots;
            favouriteCount.Text = query == "" ? $"{slots.Count:N0}" : $"{slots.Count:N0} of {order.Entries.Count:N0}";
            noFavourites.Text = query == "" ? "Drop a group or channel here\nto start your favourites" : "No matching favourites";
            noFavourites.Visibility = slots.Count == 0 ? Visibility.Visible : Visibility.Collapsed;
            int row = slots.FindIndex(s => s.Index >= index);
            SelectRow(ordered, row == -1 ? slots.Count - 1 : row, focus);
            if (length > 1 && row >= 0) ordered.SelectBlock(slots.Skip(row).Take(length));
            UpdateMove();
        }

        void UpdateMove()
        {
            var selection = SelectedSlots();
            remove.IsEnabled = selection.Count > 0;
            position.IsEnabled = selection.Count > 0;
            position.Text = selection.Count == 0 ? "" : (selection.Min() + 1).ToString();
            move.IsEnabled = false;
        }

        void MarkSaved()
        {
            var saved = order.Entries.ToHashSet();
            foreach (var station in catalogue) station.Saved = saved.Contains(station.Channel);
            UpdateAdd();
        }

        void Insert(IEnumerable<OrganiseStation> selected, int gap)
        {
            if (order.Insert(selected.Select(s => s.Channel), gap) == 0) return;
            MarkSaved();
            find.Clear();
            ShowOrder(gap);
        }

        void InsertGroup(int gap)
        {
            if (addGroup.IsEnabled) Insert(shown, gap);
        }

        void InsertSelection(int gap)
        {
            var selected = available.SelectedItems.Cast<OrganiseStation>().ToHashSet();
            Insert(shown.Where(selected.Contains), gap);
        }

        void ToggleSelected()
        {
            if (available.SelectedItems.Cast<OrganiseStation>().Any(s => !s.Saved))
                InsertSelection(order.Entries.Count);
            else
                RemoveChannels(available.SelectedItems.Cast<OrganiseStation>().Select(s => s.Channel).ToHashSet());
        }

        void RemoveChannels(HashSet<Favourite> selected)
        {
            var slotsToRemove = Enumerable.Range(0, order.Entries.Count).Where(i => selected.Contains(order.Entries[i])).ToHashSet();
            if (slotsToRemove.Count == 0) return;
            order.Remove(slotsToRemove);
            MarkSaved();
            ShowOrder(slotsToRemove.Min());
        }

        void Remove()
        {
            var selection = SelectedSlots();
            if (selection.Count == 0) return;
            bool focus = ordered.IsKeyboardFocusWithin;
            order.Remove(selection);
            MarkSaved();
            ShowOrder(selection.Min(), focus);
        }

        void MoveToPosition()
        {
            if (!move.IsEnabled || !int.TryParse(position.Text, out int number)) return;
            var selection = SelectedSlots();
            order.Move(selection, number - 1);
            ShowOrder(number - 1, true, selection.Count);
        }

        void Drop(ListBox source, int gap)
        {
            var visible = slots.Select(s => s.Index).ToList();
            if (source == groups) InsertGroup(order.Gap(visible, gap));
            else if (source == available) InsertSelection(order.Gap(visible, gap));
            else
            {
                var selected = SelectedSlots();
                if (selected.Count == 0) return;
                int start = order.Drop(visible, selected, gap);
                ShowOrder(start, true, selected.Count);
            }
        }

        addGroup.Click += (_, _) => InsertGroup(order.Entries.Count);
        add.Click += (_, _) => ToggleSelected();
        available.AddHandler(Button.ClickEvent, new RoutedEventHandler((_, e) =>
        {
            if (e.OriginalSource is not Button { DataContext: OrganiseStation station }) return;
            e.Handled = true;
            if (station.Saved) RemoveChannels([station.Channel]);
            else Insert([station], order.Entries.Count);
        }));
        remove.Click += (_, _) => Remove();
        move.Click += (_, _) => MoveToPosition();
        var drag = new OrganiseDrag(ordered, Drop);
        drag.Enable(groups, () => addGroup.IsEnabled);
        drag.Enable(available, () => available.SelectedItems.Cast<OrganiseStation>().Any(s => !s.Saved));
        drag.Enable(ordered);
        ListActions(available, ToggleSelected);
        ListActions(ordered, Remove);
        groups.SelectionChanged += (_, _) => RefreshChannels();
        available.SelectionChanged += (_, _) => UpdateAdd();
        ordered.SelectionChanged += (_, _) => UpdateMove();
        ordered.PreviewKeyDown += (_, e) =>
        {
            if (e.Key == Key.Delete)
            {
                e.Handled = true;
                if (!e.IsRepeat) Remove();
            }
            else if (Keyboard.Modifiers == ModifierKeys.Control && e.Key is Key.Up or Key.Down)
            {
                e.Handled = true;
                var selected = SelectedSlots();
                if (selected.Count == 0) return;
                int before = slots.FindIndex(s => selected.Contains(s.Index)) - 1;
                int after = slots.FindLastIndex(s => selected.Contains(s.Index)) + 2;
                if (e.Key == Key.Up && before >= 0) Drop(ordered, before);
                if (e.Key == Key.Down && after <= slots.Count) Drop(ordered, after);
            }
        };
        position.GotKeyboardFocus += (_, _) => position.SelectAll();
        position.TextChanged += (_, _) =>
        {
            var selected = SelectedSlots();
            move.IsEnabled = selected.Count > 0 && int.TryParse(position.Text, out int number) && number > 0 &&
                number <= order.Entries.Count - selected.Count + 1 && number != selected.Min() + 1;
        };
        position.PreviewKeyDown += (_, e) =>
        {
            if (e.Key != Key.Enter) return;
            e.Handled = true;
            MoveToPosition();
        };
        search.TextChanged += (_, _) => RefreshGroups("");
        find.TextChanged += (_, _) => ShowOrder(0);
        dialog.PreviewKeyDown += (_, e) =>
        {
            if (Keyboard.Modifiers == ModifierKeys.Control)
            {
                if (e.Key == Key.S) { e.Handled = true; dialog.DialogResult = true; }
                if (e.Key == Key.F)
                {
                    var input = ordered.IsKeyboardFocusWithin || find.IsKeyboardFocusWithin ? find : search;
                    input.Focus();
                    input.SelectAll();
                    e.Handled = true;
                }
            }
            if (Keyboard.Modifiers != ModifierKeys.None) return;
            if (groups.IsKeyboardFocusWithin && e.Key is Key.Right or Key.Enter)
            {
                e.Handled = true;
                SelectRow(available, 0, true);
            }
            else if (available.IsKeyboardFocusWithin && e.Key is Key.Left or Key.Right)
            {
                e.Handled = true;
                var next = e.Key == Key.Left ? groups : ordered;
                SelectRow(next, next.SelectedIndex, true);
            }
            else if (ordered.IsKeyboardFocusWithin && e.Key == Key.Left)
            {
                e.Handled = true;
                SelectRow(available, available.SelectedIndex, true);
            }
        };
        dialog.Loaded += (_, _) => search.Focus();
        MarkSaved();
        RefreshGroups(prefs.Group);
        ShowOrder(0);
        if (dialog.ShowDialog() != true) return;
        bool first = favourites.Count == 0;
        prefs.Favourites = order.Entries;
        favourites = LibraryState.Resolve(order.Entries, channels);
        if (prefs.Group == Favs && favourites.Count == 0) prefs.Group = "";
        else if (first && favourites.Count > 0) prefs.Group = Favs;
        ShowGroups();
        Filter();
        Save();
    }
}
