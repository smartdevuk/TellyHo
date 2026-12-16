using System.Diagnostics;
using System.Windows;
using System.Windows.Automation;
using System.Windows.Controls;
using System.Windows.Input;

namespace TellyHo;

public partial class Shell
{
    Source? SignInToPlex(Window owner, Source? existing = null, PlexSignInClient? client = null, Action<string>? launch = null)
    {
        var dialog = Dialog(existing == null ? "Connect Plex" : "Reconnect Plex", 515, 490, out var body);
        dialog.Owner = owner;
        var layout = new DockPanel();
        body.Children.Add(layout);
        var stages = Row();
        stages.Margin = new Thickness(0, 0, 0, 18);
        DockPanel.SetDock(stages, Dock.Top);
        layout.Children.Add(stages);

        var cancel = ButtonFor("Cancel", dialog.Close, "Flat");
        cancel.HorizontalAlignment = HorizontalAlignment.Right;
        DockPanel.SetDock(cancel, Dock.Bottom);
        layout.Children.Add(cancel);
        var feedback = Text("", 13);
        AutomationProperties.SetLiveSetting(feedback, AutomationLiveSetting.Polite);
        DockPanel.SetDock(feedback, Dock.Bottom);
        layout.Children.Add(feedback);
        var progress = new ProgressBar { Height = 3, Foreground = Mint, Background = PanelBg, BorderThickness = default };
        DockPanel.SetDock(progress, Dock.Bottom);
        layout.Children.Add(progress);
        var actions = new StackPanel { Margin = new Thickness(0, 0, 6, 0) };
        var scroll = new ScrollViewer { Content = actions, VerticalScrollBarVisibility = ScrollBarVisibility.Auto };
        layout.Children.Add(scroll);

        Source? result = null;
        string clientId = existing?.Id ?? Guid.NewGuid().ToString("N");
        var plex = client ?? new PlexSignInClient(clientId);
        NameScope.SetNameScope(dialog, new NameScope());
        dialog.RegisterName("PlexActions", actions);
        IReadOnlyList<PlexSignInClient.Profile> profiles = [];
        CancellationTokenSource? pending = null;
        dialog.Closed += (_, _) => pending?.Cancel();

        void Page(int step, string title, string subtitle)
        {
            actions.Children.Clear();
            stages.Children.Clear();
            string[] steps = ["Sign in", "Profile", "Server"];
            for (int i = 0; i < steps.Length; i++)
            {
                if (i != 0) stages.Children.Add(Label("    ›    ", 15, Muted));
                stages.Children.Add(Label($"{i + 1}   {steps[i]}", 13, step == i ? Mint : Muted, step == i));
            }
            actions.Children.Add(Label(title, 20, White, true));
            actions.Children.Add(Text(subtitle));
            scroll.ScrollToTop();
            feedback.Text = "";
        }

        Button AddButton(string text, Action click, string? style = null)
        {
            var button = ButtonFor(text, click, style);
            button.Margin = new Thickness(0, 4, 0, 4);
            button.MinHeight = 40;
            actions.Children.Add(button);
            return button;
        }

        void Choice(string glyph, string name, string detail, bool current, bool locked, Action select)
        {
            if (current) detail += "   ·   Current";
            if (locked) detail += "   ·   PIN required";
            var button = AddButton("", select);
            AutomationProperties.SetName(button, $"{name}, {detail}");
            button.HorizontalContentAlignment = HorizontalAlignment.Stretch;
            var row = new DockPanel();
            SettingsIcon(row, glyph);
            var arrow = Icon(locked ? "\uE72E" : "\uE76C", 14);
            arrow.Foreground = Muted;
            DockPanel.SetDock(arrow, Dock.Right);
            row.Children.Add(arrow);
            var info = new StackPanel { VerticalAlignment = VerticalAlignment.Center, Margin = new Thickness(0, 0, 6, 0) };
            info.Children.Add(Label(name, 16, current ? Mint : White, true));
            info.Children.Add(Label(detail, 13, Muted));
            row.Children.Add(info);
            button.Content = row;
        }

        async Task RunAsync(string message, Func<CancellationToken, Task> run, Action? recover = null)
        {
            pending?.Cancel();
            using var operation = CancellationTokenSource.CreateLinkedTokenSource(lifetime.Token);
            pending = operation;
            actions.IsEnabled = false;
            progress.IsIndeterminate = true;
            feedback.Text = message;
            feedback.Foreground = Mint;
            try
            {
                await run(operation.Token);
            }
            catch (Exception error)
            {
                if (operation.IsCancellationRequested) return;
                recover?.Invoke();
                feedback.Foreground = Attention;
                feedback.Text = error is ProviderException ? error.Message : "Plex couldn’t complete this step. Please try again.";
            }
            finally
            {
                if (operation == pending)
                {
                    pending = null;
                    progress.IsIndeterminate = false;
                    actions.IsEnabled = true;
                    if (dialog.IsVisible) actions.MoveFocus(new TraversalRequest(FocusNavigationDirection.First));
                }
            }
        }

        void StartOver()
        {
            Page(0, "Sign in with Plex", "Approve Telly Ho! in your browser or use a code on another device.");
            AddButton("Continue with Plex", async () => await StartAsync(false), "Primary");
            AddButton("Use a code", async () => await StartAsync(true));
        }

        Task StartAsync(bool manual) => RunAsync("Requesting a sign-in code…", async token =>
        {
            var challenge = await plex.BeginAsync(manual, token);
            token.ThrowIfCancellationRequested();
            using var expiry = CancellationTokenSource.CreateLinkedTokenSource(token);
            expiry.CancelAfter(challenge.Lifetime);
            int minutes = (int)Math.Ceiling(challenge.Lifetime.TotalMinutes);
            feedback.Foreground = Mint;
            actions.IsEnabled = true;
            if (manual)
            {
                Page(0, "Use another device", "Visit plex.tv/link, sign in to Plex and enter this code.");
                var code = Label(challenge.Code, 36, Mint, true);
                code.HorizontalAlignment = HorizontalAlignment.Center;
                code.Margin = new Thickness(0, 8, 0, 14);
                actions.Children.Add(code);
                AddButton("Sign in with this PC instead", async () => await StartAsync(false));
            }
            else
            {
                Page(0, "Approve Telly Ho! in your browser", "Sign in on Plex’s website and approve access, then return to this window.");
                void OpenBrowser()
                {
                    try
                    {
                        var address = plex.BrowserUrl(challenge);
                        if (launch == null) Process.Start(new ProcessStartInfo(address) { UseShellExecute = true })?.Dispose();
                        else launch(address);
                    }
                    catch (Exception)
                    {
                        feedback.Foreground = Attention;
                        feedback.Text = "Windows couldn’t open a browser. Choose Use a code to continue on another device.";
                    }
                }
                AddButton("Reopen Plex", OpenBrowser, "Primary");
                AddButton("Use a code", async () => await StartAsync(true));
                OpenBrowser();
            }
            if (feedback.Text == "") feedback.Text = $"Waiting for Plex approval…   ·   Code valid for {minutes} min";
            actions.Children.Add(Text("Plex handles your password. Windows encrypts your server connection on this PC.", 13));
            try
            {
                while (true)
                {
                    await Task.Delay(1500, expiry.Token);
                    var viewers = await plex.PollAsync(challenge, expiry.Token);
                    expiry.Token.ThrowIfCancellationRequested();
                    if (viewers == null) continue;
                    profiles = viewers;
                    ShowProfiles();
                    return;
                }
            }
            catch (OperationCanceledException) when (!token.IsCancellationRequested)
            {
                throw new ProviderException(PlexSignInClient.Expired);
            }
        }, StartOver);

        void ShowProfiles()
        {
            Page(1, "Who’s watching?", "Choose a profile to see the servers it can access.");
            foreach (var profile in profiles)
            {
                Choice("\uE77B", profile.Name, profile.Role, profile.Id == existing?.PlexProfileId, profile.Locked, async () =>
                {
                    if (profile.Locked) Unlock(profile);
                    else await FindServersAsync(profile, "");
                });
            }
            AddButton("Use another Plex account", StartOver, "Flat");
        }

        void Unlock(PlexSignInClient.Profile profile)
        {
            Page(1, "Unlock " + profile.Name, "Enter the four-digit PIN for this Plex Home profile.");
            var input = new PasswordBox
            {
                MaxLength = 4,
                FontSize = 22,
                Padding = new Thickness(10, 7, 10, 7),
                Background = PanelBg,
                Foreground = White,
                CaretBrush = Mint,
                BorderBrush = Mint,
                Margin = new Thickness(0, 6, 0, 12),
                HorizontalContentAlignment = HorizontalAlignment.Center
            };
            AutomationProperties.SetName(input, "Plex Home PIN");
            actions.Children.Add(input);
            var confirm = AddButton("Unlock profile", async () =>
            {
                string pin = input.Password;
                input.Clear();
                await FindServersAsync(profile, pin);
            }, "Primary");
            confirm.IsDefault = true;
            confirm.IsEnabled = false;
            input.PreviewTextInput += (_, e) => e.Handled = !e.Text.All(char.IsAsciiDigit);
            input.PasswordChanged += (_, _) =>
            {
                string value = input.Password;
                bool digits = value.All(char.IsAsciiDigit);
                feedback.Text = digits ? "" : "Use digits from 0 to 9.";
                feedback.Foreground = Attention;
                confirm.IsEnabled = value.Length == 4 && digits;
            };
            AddButton("Choose another profile", () => { input.Clear(); ShowProfiles(); }, "Flat");
            input.Focus();
        }

        Task FindServersAsync(PlexSignInClient.Profile profile, string pin) => RunAsync("Finding your Plex servers…", async token =>
        {
            var servers = await plex.ServersAsync(profile, pin, token);
            token.ThrowIfCancellationRequested();
            Page(2, "Choose a server", "Signed in as " + profile.Name);
            if (existing?.PlexServerId.Length > 0)
                actions.Children.Add(Text("Switching profile or server replaces this provider’s library when the import succeeds.", 13, Attention));
            foreach (var server in servers)
            {
                Choice("\uE8B2", server.Name, server.Owned ? "Your server" : "Shared with you",
                    server.Id == existing?.PlexServerId, false, async () =>
                        await RunAsync("Verifying the secure connection…", async connectionToken =>
                        {
                            var connected = await plex.ConnectAsync(server, connectionToken);
                            connectionToken.ThrowIfCancellationRequested();
                            result = connected;
                            dialog.DialogResult = true;
                        }));
            }
            AddButton("Change profile", ShowProfiles, "Flat");
        });

        dialog.ContentRendered += async (_, _) => await StartAsync(false);
        return dialog.ShowDialog() == true ? result : null;
    }
}
