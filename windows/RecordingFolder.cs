using System.IO;
using System.Windows;
using System.Windows.Controls;
using Microsoft.Win32;

namespace TellyHo;

public partial class Shell
{
    readonly HashSet<SavedVideo> archiving = [];
    readonly SemaphoreSlim archiveSlot = new(1);

    void RecordingSettings(StackPanel stack)
    {
        var form = new StackPanel();
        form.Children.Add(Label("Recording folder", 16, White, true));
        form.Children.Add(Text(@"Choose a folder on this PC, a mapped drive or a network share such as \\NAS\TV. Windows must already have write access."));
        var line = new DockPanel();
        var input = new TextBox
        {
            Text = prefs.RecordingFolder == "" ? Storage.Downloads : prefs.RecordingFolder,
            VerticalContentAlignment = VerticalAlignment.Center,
            Margin = new Thickness(0, 0, 8, 0)
        };
        System.Windows.Automation.AutomationProperties.SetName(input, "Recording folder");
        var feedback = Text("Recordings start on this PC and move to your folder when finished. If it’s unavailable, the local copy stays here. Existing recordings and travel downloads won’t move.");
        var browse = ButtonFor("Browse…", () =>
        {
            var chooser = new OpenFolderDialog { Title = "Choose a recording folder", Multiselect = false };
            if (chooser.ShowDialog(this) == true) input.Text = chooser.FolderName;
        });
        var save = ButtonFor("Save folder", async () =>
        {
            form.IsEnabled = false;
            feedback.Foreground = Mint;
            feedback.Text = "Checking that Windows can write to this folder…";
            try
            {
                string path = input.Text.Trim().Trim('"');
                string folder = await Task.Run(() => CheckFolder(path)).WaitAsync(TimeSpan.FromSeconds(15));
                if (closing) return;
                string previous = prefs.RecordingFolder;
                prefs.RecordingFolder = folder;
                try { Storage.Save("profile", prefs); }
                catch { prefs.RecordingFolder = previous; throw; }
                feedback.Text = "Recording folder saved. Applies to recordings that start from now on.";
                input.Text = folder == "" ? Storage.Downloads : folder;
            }
            catch (Exception)
            {
                feedback.Foreground = Attention;
                feedback.Text = "Couldn’t write to that folder. Check the path and permissions in File Explorer. Your previous folder is unchanged.";
            }
            finally { form.IsEnabled = true; }
        }, "Primary");
        DockPanel.SetDock(save, Dock.Right);
        DockPanel.SetDock(browse, Dock.Right);
        line.Children.Add(save);
        line.Children.Add(browse);
        line.Children.Add(input);
        form.Children.Add(line);
        form.Children.Add(feedback);
        var reset = ButtonFor("Use default folder on this PC", () =>
        {
            input.Text = Storage.Downloads;
            save.RaiseEvent(new RoutedEventArgs(Button.ClickEvent));
        }, "Flat");
        reset.HorizontalAlignment = HorizontalAlignment.Left;
        form.Children.Add(reset);
        stack.Children.Add(SettingsCard(form));
    }

    static string CheckFolder(string path)
    {
        path = path.Replace('/', '\\');
        if (!Path.IsPathFullyQualified(path) || path.StartsWith(@"\\?\") || path.StartsWith(@"\\.\")
            || path.Any(char.IsControl) || path.AsSpan(2).Contains(':')) throw new IOException();
        string folder = Path.TrimEndingDirectorySeparator(Path.GetFullPath(path));
        bool standard = folder.Equals(Path.GetFullPath(Storage.Downloads), StringComparison.OrdinalIgnoreCase);
        if (standard) Directory.CreateDirectory(folder);
        if (!Directory.Exists(folder)) throw new IOException();
        string trial = Path.Combine(folder, ".tellyho-" + Guid.NewGuid().ToString("N") + ".tmp");
        using var test = new FileStream(trial, FileMode.CreateNew, FileAccess.Write, FileShare.None, 1, FileOptions.DeleteOnClose);
        test.WriteByte(1);
        test.Flush();
        return standard ? "" : folder;
    }

    static string RecordingName(SavedVideo saved)
    {
        var invalid = Path.GetInvalidFileNameChars();
        string label = $"{saved.Item.Group} - {saved.Item.Title}";
        string clean = new(label.Take(90).Select(ch => invalid.Contains(ch) || char.IsSurrogate(ch) ? '_' : ch).ToArray());
        return $"{saved.When.LocalDateTime:yyyy-MM-dd HHmm} - {clean.Trim()} - {saved.FileName}";
    }

    async Task ArchiveRecording(SavedVideo saved)
    {
        if (closing || saved.PendingFolder == "" || !prefs.Offline.Contains(saved) || !archiving.Add(saved)) return;
        if (view == "Offline") Downloads();
        var token = lifetime.Token;
        try
        {
            await archiveSlot.WaitAsync(token);
            try
            {
                token.ThrowIfCancellationRequested();
                var archived = saved with { FileName = RecordingName(saved), RecordingFolder = saved.PendingFolder, PendingFolder = "" };
                await Task.Run(async () =>
                {
                    string path = VideoPath(archived);
                    string temp = Path.Combine(archived.RecordingFolder, Guid.NewGuid().ToString("N") + ".ts.part");
                    bool created = false;
                    try
                    {
                        using (var input = File.OpenRead(VideoPath(saved)))
                        {
                            if (input.Length != saved.Bytes || !HasCapacity(archived.RecordingFolder, saved.Bytes))
                                throw new IOException();
                            await using (var output = new FileStream(temp, FileMode.CreateNew, FileAccess.Write, FileShare.None,
                                131072, FileOptions.Asynchronous | FileOptions.SequentialScan))
                            {
                                created = true;
                                await input.CopyToAsync(output, token);
                                await output.FlushAsync(token);
                            }
                            token.ThrowIfCancellationRequested();
                            if (new FileInfo(temp).Length != saved.Bytes) throw new IOException();
                            File.Move(temp, path);
                            created = false;
                        }
                    }
                    finally
                    {
                        if (created) File.Delete(temp);
                    }
                }, token);
                int index = prefs.Offline.IndexOf(saved);
                if (index < 0) return;
                prefs.Offline[index] = archived;
                try { Storage.Save("profile", prefs); }
                catch { prefs.Offline[index] = saved; throw; }
                try { File.Delete(VideoPath(saved)); }
                catch (Exception e) when (e is IOException or UnauthorizedAccessException)
                { Toast("Recording saved. Windows also kept the working copy on this PC."); }
            }
            finally { archiveSlot.Release(); }
        }
        catch (Exception)
        {
            if (!closing) Toast("Recording kept on this PC. Check the folder and retry in Offline.");
        }
        finally
        {
            archiving.Remove(saved);
            if (!closing && view == "Offline") Downloads();
        }
    }

    // DriveInfo supports mapped drives but cannot report space for a UNC share.
    static bool HasCapacity(string folder, long bytes) => folder.StartsWith(@"\\") ||
        new DriveInfo(Path.GetPathRoot(folder)!).AvailableFreeSpace >= bytes + RecordingReserve;
}
