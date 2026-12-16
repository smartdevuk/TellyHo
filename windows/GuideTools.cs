using System.Windows;
using System.Windows.Automation;
using System.Windows.Controls;
using System.Windows.Data;
using System.Windows.Input;
using System.Windows.Threading;

namespace TellyHo;

public partial class Shell
{
    sealed record GuideChoice<T>(T Value, string Caption);

    sealed class GuideSelection : ListBox
    {
        public void SelectBlock(IEnumerable<object> items) => SetSelectedItems(items);
    }

    GuideSelection GuideList(string name, bool multiple = false, DataTemplate? template = null, string text = "Caption")
    {
        var style = new Style(typeof(ListBoxItem), (Style)FindResource(typeof(ListBoxItem)));
        style.Setters.Add(new Setter(ToolTipProperty, new Binding(text)));
        style.Setters.Add(new Setter(AutomationProperties.NameProperty, new Binding(text)));
        var list = new GuideSelection
        {
            Style = (Style)FindResource(typeof(ListBox)),
            SelectionMode = multiple ? SelectionMode.Extended : SelectionMode.Single,
            ItemContainerStyle = style,
            Padding = new Thickness(4),
            Background = Ink
        };
        if (template == null) list.DisplayMemberPath = text;
        else
        {
            list.ItemTemplate = template;
            TextSearch.SetTextPath(list, text);
        }
        AutomationProperties.SetName(list, name);
        VirtualizingPanel.SetIsVirtualizing(list, true);
        VirtualizingPanel.SetVirtualizationMode(list, VirtualizationMode.Recycling);
        return list;
    }

    static void ListActions(ListBox list, Action activate)
    {
        list.MouseDoubleClick += (_, e) =>
        {
            if (e.ChangedButton == MouseButton.Left && !OrganiseDrag.OnButton(e.OriginalSource) && ItemsControl.ContainerFromElement(list,
                (DependencyObject)e.OriginalSource) is ListBoxItem)
            {
                e.Handled = true;
                activate();
            }
        };
        list.PreviewKeyDown += (_, e) =>
        {
            if (e.Key != Key.Enter) return;
            e.Handled = true;
            if (!e.IsRepeat) activate();
        };
    }

    static void SelectRow(ListBox list, int index, bool focus = false)
    {
        if (list.Items.Count == 0) return;
        list.SelectedIndex = Math.Clamp(index, 0, list.Items.Count - 1);
        list.ScrollIntoView(list.SelectedItem);
        if (!focus) return;
        list.UpdateLayout();
        if (list.ItemContainerGenerator.ContainerFromIndex(list.SelectedIndex) is ListBoxItem item) item.Focus();
    }

    readonly HashSet<Reminder> announced = [];
    Window? reminderAlert;

    void UpdateReminders()
    {
        announced.IntersectWith(prefs.Reminders);
        Bell.Foreground = prefs.Reminders.Count > 0 ? Mint : White;
        ShowDetails();
        Save();
    }

    void RemoveEndedReminders(DateTimeOffset now)
    {
        if (prefs.Reminders.RemoveAll(r =>
        {
            if (r.Start > now) return false;
            var show = channelMap.TryGetValue(r.ChannelId, out var c) ? LibraryState.At(c, r.Start) : null;
            return show != null && show.Start == r.Start ? show.End <= now : now - r.Start > TimeSpan.FromMinutes(5);
        }) > 0) UpdateReminders();
    }

    void WatchReminder(Reminder reminder)
    {
        if (!channelMap.TryGetValue(reminder.ChannelId, out var channel))
        {
            Toast("The channel for this reminder is unavailable.");
            return;
        }
        PlayChannel(channel);
        if (live?.Id == reminder.ChannelId && prefs.Reminders.Remove(reminder)) UpdateReminders();
    }

    void ShowReminders()
    {
        reminderAlert?.Close();
        RemoveEndedReminders(DateTimeOffset.Now);
        var dialog = Dialog("Programme reminders", 620, 440, out var body);
        var layout = new DockPanel();
        body.Children.Add(layout);
        var note = Text("Keep Telly Ho! open for a reminder about a minute before each programme starts.");
        DockPanel.SetDock(note, Dock.Top);
        layout.Children.Add(note);
        var buttons = Row();
        buttons.Margin = new Thickness(0, 14, 0, 0);
        buttons.HorizontalAlignment = HorizontalAlignment.Right;
        DockPanel.SetDock(buttons, Dock.Bottom);
        layout.Children.Add(buttons);
        var list = GuideList("Programme reminders");
        var panel = new Grid();
        panel.Children.Add(list);
        var empty = Label("Choose an upcoming programme in the guide and select Remind me.", 14, Muted);
        empty.HorizontalAlignment = HorizontalAlignment.Center;
        panel.Children.Add(empty);
        layout.Children.Add(panel);
        var close = ButtonFor("Close", dialog.Close, "Flat");
        var dismiss = ButtonFor("Dismiss", Dismiss);
        var watch = ButtonFor("Watch live", Watch, "Primary");
        buttons.Children.Add(close);
        buttons.Children.Add(dismiss);
        buttons.Children.Add(watch);

        void LoadRows(int index)
        {
            list.ItemsSource = prefs.Reminders.OrderBy(r => r.Start).Select(r =>
            {
                string station = channelMap.GetValueOrDefault(r.ChannelId)?.Name ?? "Channel unavailable";
                return new GuideChoice<Reminder>(r, $"{r.Title}\n{r.Start.ToLocalTime():ddd d MMM, HH:mm}    ·    {station}");
            }).ToList();
            empty.Visibility = list.HasItems ? Visibility.Collapsed : Visibility.Visible;
            SelectRow(list, index, true);
            if (!list.HasItems) close.Focus();
        }

        void UpdateButtons()
        {
            dismiss.IsEnabled = list.SelectedItem != null;
            watch.IsEnabled = list.SelectedItem is GuideChoice<Reminder> choice && channelMap.ContainsKey(choice.Value.ChannelId);
        }

        void Dismiss()
        {
            if (list.SelectedItem is not GuideChoice<Reminder> choice) return;
            int index = list.SelectedIndex;
            prefs.Reminders.Remove(choice.Value);
            UpdateReminders();
            LoadRows(index);
        }

        void Watch()
        {
            if (list.SelectedItem is not GuideChoice<Reminder> choice || !channelMap.ContainsKey(choice.Value.ChannelId)) return;
            dialog.Close();
            WatchReminder(choice.Value);
        }
        ListActions(list, Watch);
        list.SelectionChanged += (_, _) => UpdateButtons();
        list.PreviewKeyDown += (_, e) =>
        {
            if (e.Key != Key.Delete) return;
            e.Handled = true;
            if (!e.IsRepeat) Dismiss();
        };
        dialog.Loaded += (_, _) => { LoadRows(0); UpdateButtons(); };
        dialog.ShowDialog();
    }

    void CheckReminders()
    {
        if (closing || !IsVisible || WindowState == WindowState.Minimized || reminderAlert != null
            || System.Windows.Interop.ComponentDispatcher.IsThreadModal) return;
        var now = DateTimeOffset.Now;
        RemoveEndedReminders(now);
        announced.IntersectWith(prefs.Reminders);
        var due = prefs.Reminders.Where(r => r.Start <= now.AddMinutes(1) && !announced.Contains(r)
            && channelMap.ContainsKey(r.ChannelId)).MinBy(r => r.Start);
        if (due == null || PresentationSource.FromVisual(this)?.CompositionTarget is not { } screen) return;
        announced.Add(due);
        double width = Math.Min(370, ActualWidth - 32);
        var corner = screen.TransformFromDevice.Transform(PointToScreen(new Point(ActualWidth - width - 16, 16)));
        bool focus = IsActive;
        var alert = new Window
        {
            WindowStyle = WindowStyle.None,
            ResizeMode = ResizeMode.NoResize,
            Owner = this,
            ShowInTaskbar = false,
            ShowActivated = focus,
            UseLayoutRounding = true,
            Title = "Programme reminder",
            Width = width,
            SizeToContent = SizeToContent.Height,
            Left = corner.X,
            Top = corner.Y,
            Background = Ink
        };
        reminderAlert = alert;
        var content = new StackPanel();
        alert.Content = new Border
        {
            Child = content,
            Padding = new Thickness(16, 12, 16, 14),
            Background = PanelBg,
            BorderBrush = BrushOf("#396060"),
            BorderThickness = new Thickness(1),
            CornerRadius = new CornerRadius(9)
        };
        var header = new DockPanel();
        var remaining = Label("Closes in 10s", 12, Muted);
        DockPanel.SetDock(remaining, Dock.Right);
        header.Children.Add(remaining);
        header.Children.Add(Label(due.Start > now ? "Starting soon" : "Now showing", 13, Mint, true));
        content.Children.Add(header);
        var title = Label(due.Title, 18, White, true);
        title.ToolTip = due.Title;
        title.Margin = new Thickness(0, 4, 0, 2);
        content.Children.Add(title);
        content.Children.Add(Label($"{due.Start.ToLocalTime():HH:mm}   ·   {channelMap[due.ChannelId].Name}", 14, Muted));
        var buttons = Row();
        buttons.Margin = new Thickness(0, 12, 0, 0);
        var watch = ButtonFor("Watch", () => { alert.Close(); WatchReminder(due); }, "Primary");
        var dismiss = ButtonFor("Dismiss", Dismiss);
        buttons.Children.Add(watch);
        buttons.Children.Add(dismiss);
        content.Children.Add(buttons);
        void Dismiss()
        {
            alert.Close();
            if (prefs.Reminders.Remove(due)) UpdateReminders();
        }

        alert.PreviewKeyDown += (_, e) =>
        {
            if (e.IsRepeat && e.Key is Key.Enter or Key.Space) e.Handled = true;
            else if (e.Key is Key.Left or Key.Up) { watch.Focus(); e.Handled = true; }
            else if (e.Key is Key.Right or Key.Down) { dismiss.Focus(); e.Handled = true; }
            else if (e.Key == Key.Escape) { e.Handled = true; Dismiss(); }
        };
        // A timeout leaves the programme in the bell list and never changes playback.
        int seconds = 10;
        var timer = new DispatcherTimer { Interval = TimeSpan.FromSeconds(1) };
        timer.Tick += (_, _) =>
        {
            if (--seconds == 0 || !prefs.Reminders.Contains(due)) alert.Close();
            else remaining.Text = $"Closes in {seconds}s";
        };
        alert.Closed += (_, _) => { timer.Stop(); reminderAlert = null; };
        alert.Show();
        if (focus) watch.Focus();
        timer.Start();
    }
}
