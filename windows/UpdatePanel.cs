using System.Diagnostics;
using System.Windows;
using System.Windows.Automation;
using System.Windows.Controls;

namespace TellyHo;

public partial class Shell
{
    WindowsUpdates.Release? availableUpdate;
    string updateStatus = "Check GitHub for a newer Windows installer.";
    bool updateError, checkingUpdates;
    event Action? UpdatePanelChanged;

    void AddWindowsUpdates(StackPanel stack)
    {
        var row = new DockPanel();
        SettingsIcon(row, "\uE895");
        var controls = Row();
        DockPanel.SetDock(controls, Dock.Right);
        row.Children.Add(controls);
        var info = new StackPanel { Margin = new Thickness(0, 0, 14, 0), VerticalAlignment = VerticalAlignment.Center };
        info.Children.Add(Label($"Telly Ho! for Windows   ·   {WindowsUpdates.Installed}", 16, White, true));
        var status = Text("");
        AutomationProperties.SetLiveSetting(status, AutomationLiveSetting.Polite);
        info.Children.Add(status);
        row.Children.Add(info);

        void Open(string url)
        {
            try { Process.Start(new ProcessStartInfo(url) { UseShellExecute = true })?.Dispose(); }
            catch (Exception) { Toast("Windows couldn’t open your browser. Check your default browser and try again."); }
        }
        var notes = ButtonFor("Release notes", () =>
        {
            if (availableUpdate != null) Open(availableUpdate.Notes);
        }, "Flat", "View the Windows release on GitHub");
        var download = ButtonFor("Download installer", () =>
        {
            if (availableUpdate != null) Open(availableUpdate.Installer);
        }, "Primary", "Download the Windows installer in your browser");
        var check = ButtonFor("Check for updates", CheckWindowsUpdates);
        AutomationProperties.SetAutomationId(check, "CheckWindowsUpdates");
        controls.Children.Add(notes);
        controls.Children.Add(download);
        controls.Children.Add(check);
        stack.Children.Add(SettingsCard(row));

        // A provider refresh can rebuild Settings while the GitHub request is in flight.
        void Paint()
        {
            bool found = availableUpdate != null;
            check.IsEnabled = !checkingUpdates;
            check.Content = checkingUpdates ? "Checking…" : found ? "Check again" : "Check for updates";
            notes.Visibility = download.Visibility = found ? Visibility.Visible : Visibility.Collapsed;
            status.Text = updateStatus;
            status.Foreground = updateError ? Attention : found ? Mint : Muted;
        }
        row.Loaded += (_, _) => { UpdatePanelChanged += Paint; Paint(); };
        row.Unloaded += (_, _) => UpdatePanelChanged -= Paint;
        Paint();
    }

    async void CheckWindowsUpdates()
    {
        if (checkingUpdates || closing) return;
        checkingUpdates = true;
        updateError = false;
        availableUpdate = null;
        updateStatus = "Checking Windows releases on GitHub…";
        UpdatePanelChanged?.Invoke();
        try
        {
            var latest = await WindowsUpdates.LatestAsync(lifetime.Token);
            if (latest == null) updateStatus = "No stable Windows releases have been published yet.";
            else if (latest.Version <= WindowsUpdates.Installed) updateStatus = "You’re up to date.";
            else
            {
                availableUpdate = latest;
                updateStatus = $"Version {latest.Version} is available. Close Telly Ho! before running the installer.";
            }
        }
        catch (OperationCanceledException) when (lifetime.IsCancellationRequested) { }
        catch (UpdateCheckException error)
        {
            updateError = true;
            updateStatus = error.Message;
        }
        finally
        {
            checkingUpdates = false;
            if (!closing) UpdatePanelChanged?.Invoke();
        }
    }
}
