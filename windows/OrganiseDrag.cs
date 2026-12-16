using System.Windows;
using System.Windows.Controls;
using System.Windows.Controls.Primitives;
using System.Windows.Documents;
using System.Windows.Input;
using System.Windows.Media;
using System.Windows.Threading;

namespace TellyHo;

// Each destination accepts only drags started by its own lists. No channel data leaves the app.
internal sealed class OrganiseDrag
{
    readonly ListBox target;
    readonly DispatcherTimer scroll = new() { Interval = TimeSpan.FromMilliseconds(40) };
    readonly InsertionLine line;
    ListBox? source;
    AdornerLayer? layer;
    ScrollViewer? viewer;
    VirtualizingStackPanel? rows;
    double pointer;
    DragDropEffects Effect => source == target ? DragDropEffects.Move : DragDropEffects.Copy;
    public Func<ListBox, int, int>? ClampGap { get; init; }

    public OrganiseDrag(ListBox target, Action<ListBox, int> drop)
    {
        this.target = target;
        line = new InsertionLine(target) { IsHitTestVisible = false };
        scroll.Tick += (_, _) =>
        {
            if (viewer == null) return;
            double change = pointer < 36 ? pointer - 36 : Math.Max(0, pointer - target.ActualHeight + 36);
            viewer.ScrollToVerticalOffset(viewer.VerticalOffset + change);
            viewer.UpdateLayout();
            LocateGap();
        };
        target.AllowDrop = true;
        target.PreviewDragEnter += ShowLine;
        target.PreviewDragOver += ShowLine;
        target.PreviewDragLeave += (_, _) => HideLine();
        target.PreviewDrop += (_, e) =>
        {
            if (source == null) return;
            e.Handled = true;
            e.Effects = Effect;
            pointer = e.GetPosition(target).Y;
            var gap = LocateGap();
            HideLine();
            drop(source, gap);
        };
    }

    void ShowLine(object sender, DragEventArgs e)
    {
        if (source == null) return;
        e.Handled = true;
        e.Effects = Effect;
        pointer = e.GetPosition(target).Y;
        if (layer == null)
        {
            layer = AdornerLayer.GetAdornerLayer(target);
            layer?.Add(line);
            viewer = Child<ScrollViewer>(target);
            rows = Child<VirtualizingStackPanel>(target);
        }
        scroll.IsEnabled = pointer < 36 || pointer > target.ActualHeight - 36;
        LocateGap();
    }

    public static bool OnButton(object origin)
    {
        for (var item = origin as Visual; item != null && item is not ListBoxItem; item = VisualTreeHelper.GetParent(item) as Visual)
            if (item is ButtonBase) return true;
        return false;
    }

    public void Enable(ListBox list, Func<bool>? canDrag = null)
    {
        Point? start = null;
        ListBoxItem? pendingClick = null;
        list.PreviewMouseLeftButtonDown += (_, e) =>
        {
            start = null;
            pendingClick = null;
            if (e.ClickCount != 1 || Keyboard.Modifiers != ModifierKeys.None || OnButton(e.OriginalSource) ||
                ItemsControl.ContainerFromElement(list, (DependencyObject)e.OriginalSource) is not ListBoxItem item) return;
            // Own plain clicks until release. Let WPF handle Ctrl/Shift selection and double clicks.
            if (!list.CaptureMouse()) return;
            e.Handled = true;
            start = e.GetPosition(list);
            if (item.IsSelected && list.SelectedItems.Count > 1) pendingClick = item;
            else
            {
                list.SelectedIndex = list.ItemContainerGenerator.IndexFromContainer(item);
                item.Focus();
            }
        };
        list.PreviewMouseLeftButtonUp += (_, e) =>
        {
            if (start == null) return;
            start = null;
            var clicked = pendingClick;
            pendingClick = null;
            list.ReleaseMouseCapture();
            e.Handled = true;
            if (clicked == null) return;
            list.UnselectAll();
            clicked.IsSelected = true;
            clicked.Focus();
        };
        list.LostMouseCapture += (_, _) => { start = null; pendingClick = null; };
        list.PreviewMouseMove += (_, e) =>
        {
            if (start is not { } origin || e.LeftButton != MouseButtonState.Pressed) return;
            Vector delta = e.GetPosition(list) - origin;
            if (Math.Abs(delta.X) < SystemParameters.MinimumHorizontalDragDistance &&
                Math.Abs(delta.Y) < SystemParameters.MinimumVerticalDragDistance) return;
            start = null;
            pendingClick = null;
            e.Handled = true;
            list.ReleaseMouseCapture();
            if (list.SelectedIndex < 0 || canDrag?.Invoke() == false) return;
            source = list;
            try
            {
                DragDrop.DoDragDrop(list, new DataObject("TellyHo.Order", "selection"), Effect);
            }
            finally
            {
                source = null;
                HideLine();
            }
        };
    }

    // Measure realised rows only. Include margins, empty space below the final row and an empty list.
    int LocateGap()
    {
        double y = 5, distance = double.MaxValue;
        int gap = 0;
        if (rows != null)
        {
            foreach (ListBoxItem row in rows.Children)
            {
                int index = target.ItemContainerGenerator.IndexFromContainer(row);
                if (index < 0 || !row.IsVisible) continue;
                double top = row.TranslatePoint(default, target).Y;
                bool below = pointer >= top + row.ActualHeight / 2;
                double edge = below ? top + row.ActualHeight + row.Margin.Bottom : top - row.Margin.Top;
                if (Math.Abs(edge - pointer) >= distance) continue;
                distance = Math.Abs(edge - pointer);
                y = edge;
                gap = below ? index + 1 : index;
            }
        }
        if (ClampGap != null && source != null)
        {
            int bounded = ClampGap(source, gap);
            if (bounded != gap)
            {
                y = bounded < gap ? 0 : target.ActualHeight;
                if (target.ItemContainerGenerator.ContainerFromIndex(bounded) is ListBoxItem next)
                    y = next.TranslatePoint(default, target).Y - next.Margin.Top;
                else if (bounded > 0 && target.ItemContainerGenerator.ContainerFromIndex(bounded - 1) is ListBoxItem previous)
                    y = previous.TranslatePoint(default, target).Y + previous.ActualHeight + previous.Margin.Bottom;
                gap = bounded;
            }
        }
        line.Y = Math.Clamp(y, 4, Math.Max(4, target.ActualHeight - 4));
        line.InvalidateVisual();
        return gap;
    }

    void HideLine()
    {
        scroll.Stop();
        layer?.Remove(line);
        layer = null;
        viewer = null;
        rows = null;
    }

    static T? Child<T>(DependencyObject parent) where T : DependencyObject
    {
        for (int i = 0; i < VisualTreeHelper.GetChildrenCount(parent); i++)
        {
            var child = VisualTreeHelper.GetChild(parent, i);
            if (child is T match) return match;
            if (Child<T>(child) is { } found) return found;
        }
        return null;
    }

    sealed class InsertionLine(ListBox list) : Adorner(list)
    {
        readonly Pen stroke = new((Brush)list.FindResource("Mint"), 2);
        public double Y { get; set; }
        protected override void OnRender(DrawingContext context)
        {
            var start = new Point(5, Y);
            context.DrawLine(stroke, start, new Point(Math.Max(5, ActualWidth - 10), Y));
            context.DrawEllipse(stroke.Brush, null, start, 3, 3);
        }
    }
}
