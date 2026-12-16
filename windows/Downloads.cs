using System.IO;
using System.Windows;
using System.Windows.Controls;
using System.Windows.Media;

namespace TellyHo;

public partial class Shell
{
    static string VideoTitle(MediaItem item, string seriesTitle) =>
        item.Kind == "episode" && seriesTitle != "" ? $"{seriesTitle}   ·   S{item.Season:D2} E{item.Episode:D2}" : item.Title;

    static string VideoDetails(MediaItem item, string seriesTitle, string source)
    {
        string extra = item.Kind switch
        {
            "episode" => seriesTitle == "" ? $"S{item.Season:D2} E{item.Episode:D2}" : item.Title,
            "film" => item.Year == "" ? "Film" : $"Film   ·   {item.Year}",
            "recording" => item.Group == item.Title ? "Live TV" : item.Group,
            _ => item.Group == "" ? "Catch-up" : item.Group
        };
        return source == "" ? extra : $"{extra}   ·   {source}";
    }

    static string DataSize(long bytes) => bytes >= 1L << 30 ? $"{bytes / 1073741824d:N1} GB" :
        bytes >= 1L << 20 ? $"{bytes / 1048576d:N1} MB" : $"{bytes / 1024d:N0} KB";

    static string FreeSpace()
    {
        try { return DataSize(new DriveInfo(Path.GetPathRoot(Storage.Downloads)!).AvailableFreeSpace) + " free on this drive"; }
        catch (Exception e) when (e is IOException or UnauthorizedAccessException or ArgumentException) { return ""; }
    }

    StackPanel DownloadCard(StackPanel list, string title, string subtitle, StackPanel actions, string glyph, ImageSource? cover = null)
    {
        var row = new DockPanel { Margin = new Thickness(16, 13, 8, 13) };
        DockPanel.SetDock(actions, Dock.Right);
        row.Children.Add(actions);
        var icon = Icon(glyph, 22);
        icon.Foreground = Mint;
        icon.HorizontalAlignment = HorizontalAlignment.Center;
        row.Children.Add(new Border
        {
            Width = 48, Height = 68, CornerRadius = new CornerRadius(5), Margin = new Thickness(0, 0, 16, 0),
            Background = cover == null ? Active : new ImageBrush(cover) { Stretch = Stretch.UniformToFill },
            Child = cover == null ? icon : null, VerticalAlignment = VerticalAlignment.Center
        });
        var info = new StackPanel { VerticalAlignment = VerticalAlignment.Center, Margin = new Thickness(0, 0, 12, 0) };
        info.Children.Add(Label(title, 17, White, true));
        var line = Label(subtitle, 14, Muted);
        line.Margin = new Thickness(0, 2, 0, 3);
        info.Children.Add(line);
        row.Children.Add(info);
        list.Children.Add(new Border { Background = PanelBg, CornerRadius = new CornerRadius(10), Child = row, Margin = new Thickness(0, 0, 0, 9) });
        return info;
    }

    void Downloads()
    {
        progressBar = null;
        progressText = null;
        var offset = Page.Children.OfType<ScrollViewer>().FirstOrDefault()?.VerticalOffset ?? 0;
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
        var scroll = new ScrollViewer { Content = list, VerticalScrollBarVisibility = ScrollBarVisibility.Auto };
        Page.Children.Add(scroll);
        scroll.ScrollToVerticalOffset(offset);
        // A disconnected share can take minutes to respond. Only probe external
        // destinations off the UI thread when the user asks to open a recording.
        var savedFiles = prefs.Offline.Select(video => (Video: video, Access: CanAccess(video),
            Complete: video.RecordingFolder != "" || IsComplete(video))).ToList();
        var local = savedFiles.Where(file => file.Video.RecordingFolder == "" && file.Complete).ToList();
        int readyCount = local.Count(file => file.Access && file.Video.PendingFolder == "");
        long bytes = local.Sum(file => file.Video.Bytes);
        list.Children.Add(Label("Offline", 32, White, true));
        list.Children.Add(Text(string.Join("     ·     ", new[] { $"{readyCount} ready on this PC", bytes == 0 ? "" : DataSize(bytes) + " saved", FreeSpace() }
            .Where(part => part != "")), 16));
        void Section(string title)
        {
            var heading = Label(title, 19, White, true);
            heading.Margin = new Thickness(0, 16, 0, 12);
            list.Children.Add(heading);
        }

        if (queue.Count > 0)
        {
            Section("Downloads   ·   " + queue.Count);
            list.Children.Add(Text("Keep Telly Ho! open until each video is ready."));
            foreach (var job in queue)
            {
                var actions = Row();
                actions.Children.Add(ButtonFor("Cancel", () => CancelDownload(job), "Flat"));
                var info = DownloadCard(list, VideoTitle(job.Item, job.SeriesTitle), VideoDetails(job.Item, job.SeriesTitle, job.Source.Name), actions, "\uE896");
                if (queue[0] != job) { info.Children.Add(Label("Queued", 13, Muted)); continue; }
                progressText = Label(transferStatus, 13, Mint, true);
                info.Children.Add(progressText);
                progressBar = new ProgressBar
                {
                    Minimum = 0, Maximum = 1, Height = 4, Margin = new Thickness(0, 6, 0, 0),
                    IsIndeterminate = TaskbarItemInfo!.ProgressState == System.Windows.Shell.TaskbarItemProgressState.Indeterminate,
                    Value = TaskbarItemInfo.ProgressValue, Foreground = Mint, Background = Ink, BorderThickness = new Thickness(0)
                };
                info.Children.Add(progressBar);
            }
        }

        if (failedDownloads.Count > 0) Section("Needs attention");
        foreach (var (job, error) in failedDownloads)
        {
            var actions = Row();
            actions.Children.Add(ButtonFor("Retry", () => QueueDownloads([job.Item], job.SeriesTitle, job.Poster)));
            actions.Children.Add(ButtonFor("Dismiss", () => { failedDownloads.Remove((job, error)); Downloads(); }, "Flat"));
            var info = DownloadCard(list, VideoTitle(job.Item, job.SeriesTitle), VideoDetails(job.Item, job.SeriesTitle, job.Source.Name), actions, "\uE7BA");
            info.Children.Add(Text(error, 14, Attention));
        }
        if (savedFiles.Count == 0 && queue.Count == 0 && failedDownloads.Count == 0 && prefs.Recordings.Count == 0)
        {
            var empty = new StackPanel { Width = 465, HorizontalAlignment = HorizontalAlignment.Left, Margin = new Thickness(0, 54, 0, 28) };
            empty.Children.Add(Label("Take your library with you", 24, White, true));
            empty.Children.Add(Text("Open a film or episode and choose Save offline. For a longer trip, choose Save season. You can also right-click a past programme in the guide.", 16, White));
            empty.Children.Add(Text("Save only videos you have permission to download. Plex checks your profile and library access. IPTV needs a direct video file."));
            var browse = Row();
            browse.Children.Add(ButtonFor("Films", () => Navigate("Films"), "Primary"));
            browse.Children.Add(ButtonFor("Series", () => Navigate("Series")));
            browse.Children.Add(ButtonFor("TV guide", () => Navigate("Guide"), "Flat"));
            empty.Children.Add(browse);
            list.Children.Add(empty);
        }

        if (prefs.Recordings.Count != 0 || savedFiles.Any(file => file.Video.Item.Kind == "recording")) Section("Recordings");
        if (prefs.Recordings.Any(plan => plan.Error == "")) list.Children.Add(Text(ScheduleNotice, 14, Mint));
        foreach (var plan in prefs.Recordings.OrderBy(plan => plan.Start))
        {
            var actions = Row();
            bool recording = plan == activeRecording;
            if (recording && channelMap.TryGetValue(plan.ChannelId, out var channel))
                actions.Children.Add(ButtonFor("Watch", () => PlayChannel(channel), "Primary"));
            actions.Children.Add(ButtonFor(recording ? "Stop & save" : plan.Error != "" ? "Dismiss" : "Cancel",
                () => CancelRecording(plan), "Flat"));
            var info = DownloadCard(list, plan.Title, $"{plan.ChannelName}   ·   {plan.Start.LocalDateTime:ddd d MMM, HH:mm} – {plan.End.LocalDateTime:HH:mm}", actions, "\uE7C8");
            if (plan.Error != "") info.Children.Add(Text(plan.Error, 14, Attention));
            else info.Children.Add(Label(recording ? "●  Recording now" : plan.Due(DateTimeOffset.Now) ? "Waiting for IPTV connection" : "Scheduled", 13, recording ? Danger : Mint, true));
        }
        foreach (var file in savedFiles.Where(file => file.Video.Item.Kind == "recording").OrderByDescending(file => file.Video.When))
            SavedCard(file.Video, file.Access, file.Complete);

        if (savedFiles.Any(file => file.Video.Item.Kind != "recording")) Section("On this PC");
        foreach (var file in savedFiles.Where(file => file.Video.Item.Kind != "recording").OrderByDescending(file => file.Video.When.Date)
            .ThenBy(file => file.Video.SeriesTitle == "" ? file.Video.Item.Title : file.Video.SeriesTitle)
            .ThenBy(file => file.Video.Item.Season).ThenBy(file => file.Video.Item.Episode))
            SavedCard(file.Video, file.Access, file.Complete);
        list.Children.Add(ButtonFor("Open local video    Ctrl+O", () => OpenFile(), "Flat"));

        void SavedCard(SavedVideo saved, bool access, bool complete)
        {
            var actions = Row();
            var resume = prefs.History.Find(entry => entry.Item.Id == saved.PlayId);
            bool moving = archiving.Contains(saved);
            if (complete && access && !moving)
                actions.Children.Add(ButtonFor(resume == null ? "Play" : "Resume", () => PlaySaved(saved), "Primary"));
            if (!moving && saved.PendingFolder != "" && complete)
                actions.Children.Add(ButtonFor("Retry move", () => _ = ArchiveRecording(saved), null, saved.PendingFolder));
            if (!moving) actions.Children.Add(ButtonFor("Remove", () => RemoveDownload(saved), "Flat"));
            var info = DownloadCard(list, access ? VideoTitle(saved.Item, saved.SeriesTitle) : "Plex download",
                access ? VideoDetails(saved.Item, saved.SeriesTitle, saved.SourceName) : "Access required", actions,
                !access ? "\uE72E" : saved.Item.Kind == "film" ? "\uE8B2" : "\uE7F4",
                access && complete && saved.Item.Kind != "recording" ? Art.Cover(VideoPath(saved)) : null);
            if (!access) info.Children.Add(Text(prefs.Sources.Any(saved.IsDownloadDenied)
                ? "This Plex library no longer allows downloads." : "Connect the original Plex profile and server to play.", 14, Attention));
            else if (!complete) info.Children.Add(Text(saved.Item.Kind == "recording" ? "The recording file is missing or incomplete." :
                "File missing or incomplete. Download it again from the library.", 14, Attention));
            else if (moving) info.Children.Add(Label("Saving to recording folder…", 13, Mint));
            else
            {
                string size = saved.Bytes == 0 ? "" : "   ·   " + DataSize(saved.Bytes);
                string status = resume == null ? "Ready offline" : "Resume at " + Stamp(resume.Position);
                if (saved.RecordingFolder != "") status = resume == null ? "Recording folder" : status;
                var stamp = saved.When.LocalDateTime.ToString(saved.Item.Kind == "recording" ? "d MMM yyyy, HH:mm" : "d MMM yyyy");
                info.Children.Add(Label(status + size + "   ·   " + stamp, 13, Mint, true));
                if (saved.RecordingFolder != "")
                {
                    var folder = Label(saved.RecordingFolder, 13, Muted);
                    folder.ToolTip = VideoPath(saved);
                    info.Children.Add(folder);
                }
                if (saved.PendingFolder != "")
                    info.Children.Add(Label("Kept locally. Check your recording folder and retry.", 13, Attention));
                if (saved.Item.Kind == "recording" && saved.Item.Description != "")
                    info.Children.Add(Label(saved.Item.Description, 13, Attention));
            }
        }
    }
}
