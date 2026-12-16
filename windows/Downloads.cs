using System.IO;
using System.Windows;
using System.Windows.Controls;
using System.Windows.Media;
using System.Windows.Shell;

namespace TellyHo;

public partial class Shell
{
    CancellationTokenSource? transferCts;
    string transfer = "";
    TextBlock? progressText;
    async void Download(MediaItem item)
    {
        if (SourceFor(item.SourceId) is not { } source) return;
        if (transferCts != null) { Toast("Another download is running. Check Offline."); return; }
        if (prefs.Offline.Any(x => x.Item.Id == item.Id && File.Exists(Path.Combine(Storage.Downloads, x.FileName))))
        { Toast("Already saved in Offline"); return; }
        if (current != null && SourceFor(current.SourceId)?.Kind is "Xtream" or "M3U")
        {
            if (MessageBox.Show(this, "Stop playback to download without opening a second provider stream?", "Save offline",
                MessageBoxButton.OKCancel, MessageBoxImage.Question) != MessageBoxResult.OK) return;
            StopPlayback();
            await Video.StopAsync();
        }
        using var cancel = CancellationTokenSource.CreateLinkedTokenSource(lifetime.Token);
        transferCts = cancel;
        void Report(double value)
        {
            if (transferCts != cancel) return;
            transfer = "Saving " + item.Title + (value >= 0 ? $"   ·   {value:P0}" : "…");
            if (progressText != null) progressText.Text = transfer;
            TaskbarItemInfo!.ProgressState = value < 0 ? TaskbarItemProgressState.Indeterminate : TaskbarItemProgressState.Normal;
            TaskbarItemInfo.ProgressValue = Math.Clamp(value, 0, 1);
            RefreshStatus();
        }
        Report(-1);
        if (view == "Offline") Downloads();
        try
        {
            var result = await OfflineTransfer.SaveAsync(source, item, new Progress<double>(Report), cancel.Token);
            prefs.Offline.RemoveAll(s => s.Item.Id == item.Id);
            prefs.Offline.Insert(0, result);
            Save();
            Toast("Saved offline   ·   " + item.Title);
        }
        catch (ProviderException e) { Toast(e.Message); }
        catch (OperationCanceledException) { Toast("Download cancelled"); }
        catch { Toast("Download interrupted. Check storage space and try again."); }
        finally
        {
            transferCts = null;
            transfer = "";
            TaskbarItemInfo!.ProgressState = TaskbarItemProgressState.None;
            RefreshStatus();
            if (view == "Offline") Downloads();
        }
    }

    void Downloads()
    {
        Page.Children.Clear();
        Page.Children.Add(new Border
        {
            Width = 760, Height = 608,
            HorizontalAlignment = HorizontalAlignment.Right,
            VerticalAlignment = VerticalAlignment.Top,
            IsHitTestVisible = false,
            Opacity = .65,
            OpacityMask = (Brush)FindResource("BackdropMask"),
            Background = new ImageBrush(Art.Local("offline")) { Stretch = Stretch.UniformToFill, AlignmentY = AlignmentY.Top }
        });
        var list = new StackPanel { Margin = new Thickness(38, 29, 38, 28) };
        Page.Children.Add(new ScrollViewer { Content = list, VerticalScrollBarVisibility = ScrollBarVisibility.Auto });
        list.Children.Add(Label("Offline", 32, White, true));
        list.Children.Add(Text("Your downloads on this PC", 16));
        if (transferCts != null)
        {
            var entry = new DockPanel { Margin = new Thickness(0, 14, 0, 20) };
            var cancel = ButtonFor("Cancel", () => transferCts?.Cancel());
            DockPanel.SetDock(cancel, Dock.Right);
            entry.Children.Add(cancel);
            progressText = Label(transfer, 16, Mint);
            entry.Children.Add(progressText);
            list.Children.Add(entry);
        }
        if (prefs.Offline.Count == 0)
        {
            var empty = new StackPanel { Width = 460, HorizontalAlignment = HorizontalAlignment.Left, Margin = new Thickness(0, 60, 0, 0) };
            empty.Children.Add(Label("Take a programme with you", 23, White, true));
            empty.Children.Add(Text("Right-click a past programme in the guide and choose Save offline. Look for the same option on films and episodes with a direct download link.", 16));
            empty.Children.Add(Text("Only save content you have permission to download. Playlists and Plex titles are excluded."));
            empty.Children.Add(ButtonFor("Browse guide", () => Navigate("Guide"), "Primary"));
            list.Children.Add(empty);
        }
        foreach (var saved in prefs.Offline.ToList())
        {
            var file = Path.Combine(Storage.Downloads, saved.FileName);
            var row = new DockPanel { Margin = new Thickness(12) };
            var actions = Row();
            DockPanel.SetDock(actions, Dock.Right);
            actions.Children.Add(ButtonFor("Play", () =>
            {
                if (!File.Exists(file)) { Toast("File no longer available"); return; }
                PlayMedia(new MediaItem { Id = "download:" + saved.Item.Id, Title = saved.Item.Title, Kind = "file", Url = file });
            }, "Primary"));
            actions.Children.Add(ButtonFor("Remove", () =>
            {
                if (MessageBox.Show(this, "Delete the downloaded copy of " + saved.Item.Title + "?", "Remove download", MessageBoxButton.YesNo) != MessageBoxResult.Yes) return;
                try { File.Delete(file); }
                catch { Toast("Windows could not remove this file."); return; }
                prefs.Offline.Remove(saved);
                prefs.History.RemoveAll(h => h.Item.Id == "download:" + saved.Item.Id);
                Save();
                Downloads();
            }, "Flat"));
            row.Children.Add(actions);
            var info = new StackPanel();
            info.Children.Add(Label(saved.Item.Title, 17, White, true));
            info.Children.Add(Label($"{saved.Item.Group}    •    Saved {saved.When.LocalDateTime:d MMM yyyy}", 14, Muted));
            row.Children.Add(info);
            list.Children.Add(new Border { Background = PanelBg, CornerRadius = new CornerRadius(9), Child = row, Margin = new Thickness(0, 5, 0, 5) });
        }
        list.Children.Add(ButtonFor("Open local video    Ctrl+O", () => OpenFile(), "Flat"));
    }
}
