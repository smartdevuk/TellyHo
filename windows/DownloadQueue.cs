using System.IO;
using System.Windows;
using System.Windows.Controls;
using System.Windows.Shell;

namespace TellyHo;

public partial class Shell
{
    sealed record DownloadRequest(MediaItem Item, string SeriesTitle, string Poster, Source Source);

    readonly List<DownloadRequest> queue = [];
    readonly List<(DownloadRequest Request, string Error)> failedDownloads = [];
    Task downloadPump = Task.CompletedTask;
    CancellationTokenSource? transferCts;
    string transfer = "";
    string transferStatus = "";
    TextBlock? progressText;
    ProgressBar? progressBar;
    bool DownloadingIptv => queue.Any(job => job.Source.Kind != "Plex");
    bool CanAccess(SavedVideo saved) => !saved.IsPlex ||
        prefs.Sources.Any(saved.AccessibleTo) && !prefs.Sources.Any(saved.IsDownloadDenied);
    static string VideoPath(SavedVideo saved) => Path.GetFullPath(Path.Combine(
        saved.RecordingFolder == "" ? Storage.Downloads : saved.RecordingFolder, saved.FileName));

    static bool IsComplete(SavedVideo video)
    {
        try
        {
            var file = new FileInfo(VideoPath(video));
            return file.Exists && file.Length > 0 && (video.Bytes == 0 || file.Length == video.Bytes);
        }
        catch (Exception e) when (e is IOException or UnauthorizedAccessException) { return false; }
    }

    SavedVideo? SavedCopy(MediaItem item) =>
        prefs.Offline.Find(saved => saved.Matches(SourceFor(item.SourceId), item) && CanAccess(saved) && IsComplete(saved));

    bool InQueue(MediaItem item) => queue.Any(request => request.Item.Id == item.Id);
    bool SourceBusy(Source source)
    {
        if (activeRecording?.SourceId == source.Id)
        {
            Toast("Stop this provider’s recording in Offline first.");
            return true;
        }
        if (!queue.Any(request => request.Source.Id == source.Id)) return false;
        Toast("Finish or cancel this provider’s downloads in Offline first.");
        return true;
    }

    void Download(MediaItem item) => QueueDownloads([item]);

    void QueueDownloads(IEnumerable<MediaItem> items, string seriesTitle = "", string poster = "", bool confirmSeason = false)
    {
        if (closing) return;
        var pending = items.DistinctBy(item => item.Id).Where(item => !InQueue(item) && SavedCopy(item) == null).ToList();
        if (pending.Count == 0) { Toast("Already saved or queued in Offline"); return; }
        if (SourceFor(pending[0].SourceId) is not { } source || pending.Any(item => item.SourceId != source.Id))
        { Toast("Open this title again from your library."); return; }
        if (source.Kind != "Plex" && (activeRecording != null || RecordingDue()))
        { Toast("Finish the recording in Offline before downloading from IPTV."); return; }
        if (confirmSeason)
        {
            string season = pending[0].Season == 0 ? "Specials" : $"Season {pending[0].Season}";
            string amount = pending.Count == 1 ? "1 episode" : $"{pending.Count} episodes";
            if (MessageBox.Show(this, $"Save {amount} from {seriesTitle} · {season}?\n\nEach episode downloads in its original quality, one at a time. Keep Telly Ho! open until they’re ready. {FreeSpace()}",
                "Save season offline", MessageBoxButton.OKCancel, MessageBoxImage.Question) != MessageBoxResult.OK) return;
        }
        if (source.Kind != "Plex" && current != null && SourceFor(current.SourceId)?.Kind is "Xtream" or "M3U")
        {
            if (MessageBox.Show(this, "Stop playback to download without opening a second provider stream?", "Save offline",
                MessageBoxButton.OKCancel, MessageBoxImage.Question) != MessageBoxResult.OK) return;
            StopPlayback();
        }
        foreach (var item in pending)
        {
            failedDownloads.RemoveAll(failure => failure.Request.Item.Id == item.Id);
            queue.Add(new(item, seriesTitle, poster == "" ? item.Poster : poster, source));
        }
        if (downloadPump.IsCompleted) downloadPump = RunQueue();
        else if (view == "Offline") Downloads();
        Toast(pending.Count == 1 ? "Added to Offline   ·   " + pending[0].Title : $"Added {pending.Count} episodes to Offline");
    }

    async Task RunQueue()
    {
        // Reserve the queue before yielding so rapid clicks can't start a second provider stream.
        await Task.Yield();
        while (!closing && queue.Count > 0)
        {
            if (queue[0].Source.Kind != "Plex" && (activeRecording != null || RecordingDue()))
            {
                CheckRecordings();
                transferStatus = "Waiting for recording";
                if (progressText != null) progressText.Text = transferStatus;
                await Task.Delay(500);
                continue;
            }
            var request = queue[0];
            using var cancel = CancellationTokenSource.CreateLinkedTokenSource(lifetime.Token);
            transferCts = cancel;
            ReportProgress(cancel, -1);
            if (view == "Offline") Downloads();
            try
            {
                // Drain the native player's worker even when Stop was just pressed.
                if (current == null && request.Source.Kind != "Plex") await Video.StopAsync().WaitAsync(cancel.Token);
                var saved = await OfflineTransfer.SaveAsync(request.Source, request.Item,
                    new Progress<double>(value => ReportProgress(cancel, value)), cancel.Token);
                RecordDownload(request, saved with { SeriesTitle = request.SeriesTitle });
                if (!closing && queue.Count == 1) Toast("Saved offline   ·   " + request.Item.Title);
            }
            catch (OperationCanceledException) when (cancel.IsCancellationRequested) { }
            catch (Exception error)
            {
                string reason = error is ProviderException ? error.Message : "Download interrupted. Check storage space and try again.";
                failedDownloads.Add((request, reason));
                if (!closing) Toast("Download failed   ·   See Offline for details");
            }
            finally
            {
                transferCts = null;
                queue.RemoveAt(0);
            }
        }
        transfer = "";
        TaskbarItemInfo!.ProgressState = TaskbarItemProgressState.None;
        if (closing) return;
        RefreshStatus();
        if (view == "Offline") Downloads();
    }

    void RecordDownload(DownloadRequest request, SavedVideo saved)
    {
        if (!CanAccess(saved))
        {
            File.Delete(VideoPath(saved));
            throw new ProviderException("Plex access changed during the download. Check this profile and its library permissions.");
        }
        var previous = prefs.Offline;
        var obsolete = previous.FindAll(s => s.Matches(request.Source, request.Item) && !IsComplete(s));
        prefs.Offline = previous.Except(obsolete).Append(saved).ToList();
        try { Storage.Save("profile", prefs); }
        catch
        {
            prefs.Offline = previous;
            File.Delete(VideoPath(saved));
            throw;
        }
        foreach (var old in obsolete)
        {
            try { DeleteVideoFiles(old); } catch (IOException) { } catch (UnauthorizedAccessException) { }
        }
        Art.SaveCover(request.Poster, VideoPath(saved));
    }

    void ReportProgress(CancellationTokenSource cancel, double value)
    {
        if (cancel != transferCts || closing) return;
        transferStatus = value < 0 ? "Downloading…" : $"Downloading   ·   {value:P0}";
        transfer = transferStatus + "    " + queue[0].Item.Title + (queue.Count > 1 ? $"    ·    {queue.Count - 1} queued" : "");
        if (progressText != null) progressText.Text = transferStatus;
        TaskbarItemInfo!.ProgressState = value < 0 ? TaskbarItemProgressState.Indeterminate : TaskbarItemProgressState.Normal;
        TaskbarItemInfo.ProgressValue = Math.Clamp(value, 0, 1);
        if (progressBar != null)
        {
            progressBar.IsIndeterminate = value < 0;
            progressBar.Value = TaskbarItemInfo.ProgressValue;
        }
        RefreshStatus();
    }

    void CancelDownload(DownloadRequest request)
    {
        if (queue.FirstOrDefault() == request && transferCts != null) transferCts.Cancel();
        else queue.Remove(request);
        Downloads();
    }

    async void PlaySaved(SavedVideo saved)
    {
        if (archiving.Contains(saved)) { Toast("Wait for this recording to finish moving."); return; }
        if (saved.RecordingFolder != "")
        {
            Toast("Opening recording…");
            bool connected = await Task.Run(() => IsComplete(saved));
            if (closing || view != "Offline" || !prefs.Offline.Contains(saved)) return;
            if (!connected) { Toast("Recording unavailable. Check your network or recording folder."); return; }
        }
        if (!CanAccess(saved)) { Toast("Switch back to the Plex profile that saved this video."); return; }
        if (saved.RecordingFolder == "" && !IsComplete(saved)) { Toast("File missing or incomplete. Download it again."); Downloads(); return; }
        PlayMedia(new MediaItem { Id = saved.PlayId, Title = VideoTitle(saved.Item, saved.SeriesTitle),
            Kind = saved.Item.Kind == "recording" ? "recording-file" : "file", Url = VideoPath(saved) });
    }

    static void DeleteVideoFiles(SavedVideo saved)
    {
        string file = VideoPath(saved);
        if (saved.Item.Kind != "recording") File.Delete(Path.ChangeExtension(file, ".jpg"));
        File.Delete(file);
    }

    async void RemoveDownload(SavedVideo saved)
    {
        if (current?.Id == saved.PlayId) { Toast("Stop the video before removing it."); return; }
        string title = CanAccess(saved) ? VideoTitle(saved.Item, saved.SeriesTitle) : "this protected Plex video";
        string question = saved.RecordingFolder != "" ? $"Delete this recording from the recording folder for everyone who uses it?\n\n{VideoPath(saved)}" : $"Delete the saved copy of {title}?";
        if (MessageBox.Show(this, question, "Remove video", MessageBoxButton.YesNo) != MessageBoxResult.Yes) return;
        if (!prefs.Offline.Contains(saved) || archiving.Contains(saved) || current?.Id == saved.PlayId) return;
        try
        {
            if (saved.RecordingFolder == "") DeleteVideoFiles(saved);
            else await Task.Run(() =>
            {
                if (!Directory.Exists(saved.RecordingFolder) || !IsComplete(saved)) throw new IOException();
                DeleteVideoFiles(saved);
            });
        }
        catch (Exception e) when (e is IOException or UnauthorizedAccessException) { Toast("Windows could not remove this file."); return; }
        prefs.Offline.Remove(saved);
        prefs.History.RemoveAll(h => h.Item.Id == saved.PlayId);
        Save();
        if (view == "Offline") Downloads();
    }
}
