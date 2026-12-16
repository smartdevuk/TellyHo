using System.IO;
using System.Windows;
using System.Windows.Controls;

namespace TellyHo;

public partial class Shell
{
    RecordingPlan? activeRecording;
    Task recordingTask = Task.CompletedTask;
    CancellationTokenSource? stopRecording;
    const long RecordingReserve = 512L * 1024 * 1024;
    const string ScheduleNotice = "Keep Telly Ho! running and this PC awake and online. You can minimise the app.";

    static string RecordingPath(RecordingPlan plan)
    {
        if (!Guid.TryParseExact(plan.Id, "N", out _)) throw new InvalidDataException();
        return Path.Combine(Storage.Downloads, plan.Id + ".ts.part");
    }

    void RecordingOption(ContextMenu menu, Channel channel, Programme? programme)
    {
        bool future = programme?.Start > DateTimeOffset.Now;
        var existing = !future && activeRecording?.ChannelId == channel.Id ? activeRecording :
            prefs.Recordings.Find(plan => plan.Error == "" && plan.Matches(channel, programme));
        if (existing != null)
        {
            Option(menu, existing == activeRecording ? "Stop recording" : "Cancel scheduled recording", () => CancelRecording(existing));
            return;
        }
        Option(menu, future ? "Schedule recording…" : "Record now…", () =>
        {
            if (programme?.End <= DateTimeOffset.Now) { Toast("This programme has finished."); return; }
            var plan = RecordingPlan.Create(channel, programme, DateTimeOffset.Now);
            if (ConfirmRecording(plan)) ScheduleRecording(plan);
        });
    }

    bool ConfirmRecording(RecordingPlan plan)
    {
        bool later = plan.Start > DateTimeOffset.Now;
        var dialog = Dialog(later ? "Schedule recording" : "Record now", 510, 386, out var body);
        var layout = new DockPanel();
        body.Children.Add(layout);
        var buttons = Row();
        buttons.Margin = new Thickness(0, 10, 0, 0);
        buttons.HorizontalAlignment = HorizontalAlignment.Right;
        buttons.Children.Add(ButtonFor("Cancel", dialog.Close, "Flat"));
        buttons.Children.Add(ButtonFor(later ? "Schedule recording" : "Record now", () => dialog.DialogResult = true, "Primary"));
        DockPanel.SetDock(buttons, Dock.Bottom);
        layout.Children.Add(buttons);
        var description = new StackPanel();
        layout.Children.Add(new ScrollViewer { Content = description, VerticalScrollBarVisibility = ScrollBarVisibility.Auto });
        description.Children.Add(Label(plan.Title, 19, White, true));
        string from = later ? plan.Start.LocalDateTime.ToString("ddd d MMM, HH:mm") : "Now";
        description.Children.Add(Text($"{plan.ChannelName}    ·    {from} – {plan.End.LocalDateTime:HH:mm}", 15, Mint));
        description.Children.Add(new Border
        {
            Background = Active, Padding = new Thickness(14, 9, 14, 4), CornerRadius = new CornerRadius(8),
            Child = Text(ScheduleNotice, 15, White)
        });
        description.Children.Add(Text("Recording uses your IPTV connection. You can watch this channel while it records. Other IPTV playback will stop. Finish IPTV downloads before recording starts."));
        description.Children.Add(Text("Find the recording in Offline. Only record programmes you have permission to save.", 13));
        return dialog.ShowDialog() == true;
    }

    bool ScheduleRecording(RecordingPlan plan)
    {
        if (plan.End <= DateTimeOffset.Now) { Toast("This programme has finished."); return false; }
        if (prefs.Recordings.Find(plan.Overlaps) is { } conflict)
        {
            Toast($"Already recording {conflict.Title} at that time. Manage recordings in Offline.");
            return false;
        }
        if (plan.Due(DateTimeOffset.Now) && DownloadingIptv)
        { Toast("Finish or cancel the IPTV download in Offline before recording."); return false; }
        prefs.Recordings.Add(plan);
        try { Storage.Save("profile", prefs); }
        catch
        {
            prefs.Recordings.Remove(plan);
            Toast("Couldn’t save the recording schedule. Check your free space.");
            return false;
        }
        Toast("Recording scheduled   ·   " + ScheduleNotice);
        CheckRecordings();
        RecordingsChanged();
        return true;
    }

    void CancelRecording(RecordingPlan plan)
    {
        if (plan == activeRecording) { stopRecording?.Cancel(); return; }
        prefs.Recordings.Remove(plan);
        Save();
        RecordingsChanged();
    }

    bool ConfirmExitWithRecordings()
    {
        if (archiving.Count > 0 && MessageBox.Show(this, "Telly Ho! is still moving a recording to your chosen folder. If you exit now the local copy will be kept. Exit anyway?",
            "Saving a recording", MessageBoxButton.YesNo, MessageBoxImage.Question, MessageBoxResult.No) != MessageBoxResult.Yes) return false;
        if (activeRecording == null && !prefs.Recordings.Any(plan => plan.Error == "")) return true;
        string warning = activeRecording != null ? "Exiting now stops your recording. The part recorded so far will be kept if playable." :
            "You have scheduled recordings. They can’t start while Telly Ho! is closed.";
        return MessageBox.Show(this, warning + "\n\n" + ScheduleNotice + "\n\nExit anyway?", "Recordings",
            MessageBoxButton.YesNo, MessageBoxImage.Question, MessageBoxResult.No) == MessageBoxResult.Yes;
    }

    void PowerForPlayback(bool playing) => SetThreadExecutionState(Continuous | (playing ? 3u : activeRecording != null ? 1u : 0u));
    bool RecordingDue() => prefs.Recordings.Any(plan => plan.Due(DateTimeOffset.Now));

    void RecordingsChanged()
    {
        if (closing) return;
        RefreshStatus();
        Guide.Scheduled = prefs.Recordings.Where(plan => plan.Error == "").Select(plan => (plan.ChannelId, plan.Start)).ToHashSet();
        Guide.InvalidateVisual();
        if (view == "Offline") Downloads();
    }

    void RestoreRecordings()
    {
        foreach (var plan in prefs.Recordings.Where(plan => plan.Started.HasValue && plan.Error == "").ToList())
            FinaliseRecording(plan, "Interrupted when the app closed.");
        RecordingsChanged();
    }

    void CheckRecordings()
    {
        if (closing || activeRecording != null || prefs.Recordings.Count == 0) return;
        var now = DateTimeOffset.Now;
        bool changed = false;
        foreach (var plan in prefs.Recordings.Where(plan => plan.Error == "" && plan.End <= now))
        {
            plan.Error = "Missed recording. Keep Telly Ho! running, this PC awake and the IPTV connection available.";
            changed = true;
        }
        if (changed) { Save(); RecordingsChanged(); }
        var next = prefs.Recordings.Find(plan => plan.Due(now));
        if (next == null || transferCts != null && queue.FirstOrDefault()?.Source.Kind != "Plex") return;
        if (!channelMap.TryGetValue(next.ChannelId, out var channel) || channel.SourceId != next.SourceId ||
            channel.Name != next.ChannelName || SourceFor(next.SourceId) is not { Kind: "M3U" or "Xtream" } source)
        {
            next.Error = "The original channel is no longer available. Refresh the guide and schedule it again.";
            Save();
            RecordingsChanged();
            return;
        }
        activeRecording = next;
        stopRecording = CancellationTokenSource.CreateLinkedTokenSource(lifetime.Token);
        recordingTask = RecordAsync(next, source, channel, stopRecording.Token);
        RecordingsChanged();
    }

    async Task RecordAsync(RecordingPlan plan, Source source, Channel channel, CancellationToken token)
    {
        await Task.Yield();
        string? warning = null;
        bool monitor = live?.Id == plan.ChannelId;
        try
        {
            string temporary = RecordingPath(plan);
            Directory.CreateDirectory(Storage.Downloads);
            var drive = new DriveInfo(Path.GetPathRoot(temporary)!);
            if (drive.AvailableFreeSpace <= RecordingReserve) throw new ProviderException("Not enough free space to record.");
            plan.Started = DateTimeOffset.Now;
            if (!plan.Manual && plan.Started - plan.Start > TimeSpan.FromMinutes(1))
                warning = $"Recorded from {plan.Started.Value.LocalDateTime:HH:mm}.";
            plan.RecordingFolder = prefs.RecordingFolder;
            Storage.Save("profile", prefs);
            if (current != null && !monitor && SourceFor(current.SourceId)?.Kind is "Xtream" or "M3U") StopPlayback();
            if (monitor || current == null) await Video.StopAsync();
            token.ThrowIfCancellationRequested();
            PowerForPlayback(Video.State == PlaybackState.Playing);
            await using var recorder = new VideoSurface.NativeRecorder();
            await recorder.StartAsync(channel.Url, source.UserAgent, temporary, token);
            if (monitor && live?.Id == plan.ChannelId) Video.Play(channel.Url, recording: temporary);
            Toast($"Recording {plan.Title} until {plan.End.LocalDateTime:HH:mm}   ·   Offline");
            long size = 0;
            long lastWrite = Environment.TickCount64;
            while (DateTimeOffset.Now < plan.End)
            {
                await Task.Delay(450, token);
                var state = await recorder.StateAsync();
                var file = new FileInfo(temporary);
                if (file.Exists && file.Length > size)
                {
                    size = file.Length;
                    lastWrite = Environment.TickCount64;
                }
                if (drive.AvailableFreeSpace <= RecordingReserve)
                    throw new ProviderException("Recording stopped because this drive is low on space.");
                if (DateTimeOffset.Now < plan.End && state is (PlaybackState.Error or PlaybackState.Ended or PlaybackState.Stopped))
                    throw new ProviderException("The channel stream ended early.");
                if (Environment.TickCount64 - lastWrite > 45000)
                    throw new ProviderException("No data arrived for 45 seconds. Check the channel or connection.");
            }
        }
        catch (OperationCanceledException) when (token.IsCancellationRequested)
        {
            warning = "Recording stopped early.";
        }
        catch (Exception error)
        {
            warning = error is ProviderException ? error.Message : "Recording interrupted. Check the channel and free space.";
        }
        finally
        {
            bool watching = live?.Id == plan.ChannelId;
            // Release the local reader before moving the TS to its permanent location.
            if (watching) await Video.StopAsync();
            FinaliseRecording(plan, warning);
            activeRecording = null;
            stopRecording?.Dispose();
            stopRecording = null;
            if (!closing)
            {
                PowerForPlayback(Video.State == PlaybackState.Playing);
                RecordingsChanged();
                if (watching && live?.Id == plan.ChannelId)
                {
                    if (RecordingDue() || DownloadingIptv) StopPlayback();
                    else Video.Play(channel.Url, userAgent: source.UserAgent);
                }
                Toast(plan.Error == "" ? $"Recording saved in Offline   ·   {plan.Title}" : plan.Error);
            }
        }
    }

    void FinaliseRecording(RecordingPlan plan, string? warning)
    {
        try
        {
            string file = RecordingPath(plan);
            string name = plan.Id + ".ts";
            string target = Path.Combine(Storage.Downloads, name);
            string output = File.Exists(target) ? target : file;
            if (!File.Exists(output) || !IsTransportStream(output))
            {
                plan.Error = warning ?? "The recording contained no usable video.";
                if (output == file) File.Delete(file);
            }
            else
            {
                if (output == file) File.Move(file, target);
                var item = new MediaItem
                {
                    Id = "recording:" + plan.Id, SourceId = plan.SourceId, Kind = "recording",
                    Title = plan.Title, Group = plan.ChannelName, Description = warning ?? ""
                };
                var saved = new SavedVideo(item, name, plan.Started ?? plan.Start)
                {
                    Bytes = new FileInfo(target).Length,
                    PendingFolder = plan.RecordingFolder
                };
                prefs.Offline.Add(saved);
                prefs.Recordings.Remove(plan);
                if (saved.PendingFolder != "" && !closing) _ = ArchiveRecording(saved);
            }
        }
        catch (Exception e) when (e is IOException or UnauthorizedAccessException)
        {
            plan.Error = "Couldn’t finish this recording. Check your storage and permissions.";
        }
        Save();
    }

    static bool IsTransportStream(string path)
    {
        using var input = File.OpenRead(path);
        Span<byte> sample = stackalloc byte[188 * 5];
        if (input.Length < 188 * 40) return false;
        input.ReadExactly(sample);
        for (int index = 0; index < sample.Length; index += 188)
            if (sample[index] != 0x47) return false;
        return true;
    }
}
