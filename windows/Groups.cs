using System.Windows;
using System.Windows.Controls;
using System.Windows.Input;

namespace TellyHo;

public partial class Shell
{
    List<Group> OrderedGroups()
    {
        var byName = groupList.ToDictionary(g => g.Name);
        var pinned = prefs.Pinned.ToHashSet();
        return LibraryState.OrderedGroupNames(byName.Keys, prefs)
            .Select(name => byName[name] with { Pinned = pinned.Contains(name) }).ToList();
    }

    void BindGroupActions()
    {
        var drag = new OrganiseDrag(Groups, (list, gap) =>
        {
            if (list.SelectedItem is Group group) MoveGroup(group, gap);
        })
        {
            ClampGap = (list, gap) =>
            {
                int boundary = list.Items.Cast<Group>().TakeWhile(g => g.Pinned).Count();
                return list.SelectedItem is Group { Pinned: true } ? Math.Min(gap, boundary) : Math.Max(gap, boundary);
            }
        };
        drag.Enable(Groups);
        Groups.PreviewMouseRightButtonDown += (_, e) =>
        {
            if (ItemsControl.ContainerFromElement(Groups, (DependencyObject)e.OriginalSource) is not ListBoxItem { Content: Group group }) return;
            e.Handled = true;
            GroupMenu(group, true).IsOpen = true;
        };
        Groups.PreviewKeyDown += (_, e) =>
        {
            if (Groups.SelectedItem is not Group group) return;
            if (e.Key == Key.Apps || e.Key == Key.F10 && Keyboard.Modifiers == ModifierKeys.Shift)
            {
                e.Handled = true;
                GroupMenu(group, false).IsOpen = true;
            }
            if (e.Key is Key.Up or Key.Down && Keyboard.Modifiers == ModifierKeys.Control)
            {
                e.Handled = true;
                MoveGroup(group, Groups.SelectedIndex + (e.Key == Key.Up ? -1 : 2));
            }
        };
    }

    ContextMenu GroupMenu(Group group, bool mouse)
    {
        var anchor = Groups.ItemContainerGenerator.ContainerFromItem(group) as FrameworkElement ?? Groups;
        var m = Menu(anchor, mouse);
        Option(m, group.Pinned ? "Unpin group" : "Pin group", () => TogglePinGroup(group));
        int index = Groups.Items.IndexOf(group);
        var matching = Groups.Items.Cast<Group>().Where(g => g.Pinned == group.Pinned).ToList();
        if (matching.Count > 1 && index >= 0)
        {
            if (group != matching[0]) Option(m, "Move to top", () => MoveGroup(group, 0));
            Option(m, "Move to position…", () => ChooseGroupPosition(group, matching));
        }
        return m;
    }

    void TogglePinGroup(Group group)
    {
        bool pinned = !prefs.Pinned.Remove(group.Name);
        if (pinned) prefs.Pinned.Insert(0, group.Name);
        ShowGroups();
        Save();
        if (pinned) RevealGroup(group.Name, false);
        Toast(pinned ? $"Pinned {group.Name}" : $"Unpinned {group.Name}");
    }

    void RevealGroup(string name, bool focus)
    {
        var group = Groups.Items.Cast<Group>().FirstOrDefault(g => g.Name == name);
        if (group == null) return;
        Groups.ScrollIntoView(group);
        if (!focus) return;
        Groups.UpdateLayout();
        if (Groups.ItemContainerGenerator.ContainerFromItem(group) is ListBoxItem item) item.Focus();
    }

    void MoveGroup(Group group, int gap)
    {
        var shown = Groups.Items.Cast<Group>().Select(g => g.Name).ToList();
        if (!LibraryState.MoveGroup(prefs, groupList.Select(g => g.Name), shown, group.Name, gap)) return;
        ShowGroups();
        RevealGroup(group.Name, prefs.Group == group.Name);
        pendingSave.Stop();
        pendingSave.Start();
    }

    void ChooseGroupPosition(Group group, List<Group> matching)
    {
        var dialog = Dialog("Move group", 420, 245, out var body);
        var stack = new StackPanel();
        body.Children.Add(stack);
        stack.Children.Add(Label(group.Name, 16, White, true));
        string section = group.Pinned ? "pinned groups" : "groups";
        if (GroupQuery.Text.Trim().Length > 0) section = "matching " + section;
        stack.Children.Add(Text($"Choose a position from 1 to {matching.Count} in {section}."));
        var row = Row();
        stack.Children.Add(row);
        var number = new TextBox { Text = (matching.IndexOf(group) + 1).ToString(), Width = 90, MaxLength = 6, Margin = new Thickness(0, 0, 12, 0) };
        row.Children.Add(number);
        var submit = ButtonFor("Move", () => dialog.DialogResult = true, "Primary");
        submit.IsDefault = true;
        row.Children.Add(submit);
        row.Children.Add(ButtonFor("Cancel", dialog.Close, "Flat"));
        number.TextChanged += (_, _) => submit.IsEnabled = int.TryParse(number.Text, out var n) && n > 0 && n <= matching.Count;
        dialog.Loaded += (_, _) => { number.Focus(); number.SelectAll(); };
        if (dialog.ShowDialog() != true || !int.TryParse(number.Text, out int position) || position < 1 || position > matching.Count) return;
        var target = Groups.Items.IndexOf(matching[position - 1]);
        if (target >= 0) MoveGroup(group, target + (position - 1 > matching.IndexOf(group) ? 1 : 0));
    }
}
