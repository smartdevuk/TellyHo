using System.Windows;
using System.Windows.Automation;
using System.Windows.Controls;
using System.Windows.Media;

namespace TellyHo;

public partial class Shell
{
    string job = "";
    string refreshingId = "";
    const string RefreshCancelled = "Refresh cancelled.";
    bool editingSource, savingSource;
    CancellationTokenSource? sourceOperation;
    readonly Dictionary<string, string> sourceErrors = [];
    readonly Dictionary<string, DateTimeOffset> lastAttempts = [];
    static readonly Brush Attention = BrushOf("#FFCA84"), Danger = BrushOf("#FF9C9C");

    static string SourceKind(string kind) => kind switch
    {
        "Xtream" => "Xtream Codes",
        "M3U" => "M3U playlist",
        _ => "Plex"
    };

    static Border SettingsCard(UIElement content) => new()
    {
        Background = BrushOf("#121D29"),
        BorderBrush = BrushOf("#243342"),
        BorderThickness = new Thickness(1),
        CornerRadius = new CornerRadius(12),
        Padding = new Thickness(20, 16, 14, 16),
        Margin = new Thickness(0, 0, 0, 10),
        Child = content
    };

    static void SettingsIcon(DockPanel row, string glyph)
    {
        var symbol = Icon(glyph, 20);
        symbol.Foreground = Mint;
        symbol.HorizontalAlignment = HorizontalAlignment.Center;
        row.Children.Add(new Border
        {
            Child = symbol,
            Background = Active,
            CornerRadius = new CornerRadius(12),
            Margin = new Thickness(0, 0, 16, 0),
            Width = 46,
            Height = 46,
            VerticalAlignment = VerticalAlignment.Center
        });
    }

    void Settings()
    {
        Page.Children.Clear();
        var stack = new StackPanel { Margin = new Thickness(36, 26, 36, 28), MaxWidth = 990 };
        Page.Children.Add(new ScrollViewer { Content = stack, VerticalScrollBarVisibility = ScrollBarVisibility.Auto });
        var header = new DockPanel { Margin = new Thickness(0, 0, 0, 22) };
        var add = ButtonFor("+   Add provider", () => EditSource(), "Primary");
        add.IsEnabled = ready && sourceOperation == null;
        DockPanel.SetDock(add, Dock.Right);
        header.Children.Add(add);
        header.Children.Add(Label("Settings", 28, White, true));
        stack.Children.Add(header);

        void Heading(string title, int top)
        {
            var label = Label(title, 18, White, true);
            label.Margin = new Thickness(0, top, 0, 12);
            stack.Children.Add(label);
        }
        Heading("Providers", 0);
        if (prefs.Sources.Count == 0)
        {
            var row = new DockPanel();
            SettingsIcon(row, "\uE8A9");
            var info = new StackPanel();
            info.Children.Add(Label("Connect your first provider", 16, White, true));
            info.Children.Add(Text("Add an Xtream Codes account, an M3U playlist or a Plex server to open your own library."));
            row.Children.Add(info);
            stack.Children.Add(SettingsCard(row));
        }
        foreach (var source in prefs.Sources)
        {
            stack.Children.Add(SourceCard(source));
        }
        var privacy = Row();
        privacy.Margin = new Thickness(4, 2, 0, 0);
        privacy.Children.Add(Icon("\uE72E", 13));
        privacy.Children.Add(Label("   Windows encrypts provider details for your account on this PC.", 13, Muted));
        stack.Children.Add(privacy);

        Heading("Playback and updates", 24);
        void Preference(string title, string subtitle, string symbol, bool enabled, Action<bool> apply)
        {
            var row = new DockPanel();
            SettingsIcon(row, symbol);
            var toggle = new Button { Style = (Style)FindResource("Flat"), Margin = new Thickness(0, 0, 6, 0) };
            toggle.Padding = new Thickness(8, 6, 8, 6);
            toggle.VerticalAlignment = VerticalAlignment.Center;
            var knob = new Border { Width = 16, Height = 16, CornerRadius = new CornerRadius(8) };
            var track = new Border { Width = 42, Height = 24, Padding = new Thickness(4), CornerRadius = new CornerRadius(12), Child = knob };
            toggle.Content = track;
            void Paint()
            {
                track.Background = enabled ? Mint : BrushOf("#415365");
                knob.Background = enabled ? Ink : White;
                knob.HorizontalAlignment = enabled ? HorizontalAlignment.Right : HorizontalAlignment.Left;
                AutomationProperties.SetName(toggle, title + (enabled ? ", on" : ", off"));
                toggle.ToolTip = enabled ? "Turn off" : "Turn on";
            }
            Paint();
            toggle.Click += (_, _) =>
            {
                enabled = !enabled;
                Paint();
                apply(enabled);
                Save();
            };
            DockPanel.SetDock(toggle, Dock.Right);
            row.Children.Add(toggle);
            var info = new StackPanel();
            info.Children.Add(Label(title, 16, White, true));
            info.Children.Add(Text(subtitle));
            row.Children.Add(info);
            stack.Children.Add(SettingsCard(row));
        }
        Preference("Resume the last channel", "Play your most recent live channel when the app opens.", "\uE768",
            prefs.AutoPlay, value => prefs.AutoPlay = value);
        Preference("Refresh providers daily", "Check for new channels, programmes and titles every 24 hours while the app is open.", "\uE72C",
            prefs.AutoRefresh, value => prefs.AutoRefresh = value);
        AddWindowsUpdates(stack);
        Heading("Recordings", 22);
        RecordingSettings(stack);
        if (!VideoSurface.VlcInstalled) stack.Children.Add(VlcPrompt());
        var licences = ButtonFor("Software licences", ShowSoftwareLicences, "Flat");
        licences.HorizontalAlignment = HorizontalAlignment.Left;
        stack.Children.Add(licences);
    }

    void ShowSoftwareLicences()
    {
        var dialog = Dialog("Software licences", 780, 550, out var body);
        static string Notices(string name)
        {
            using var reader = new System.IO.StreamReader(typeof(App).Assembly.GetManifestResourceStream(name)!);
            return reader.ReadToEnd();
        }
        body.Children.Add(new TextBox
        {
            Text = Notices("LibVlcNotices") + "\n\n.NET runtime\n\n" + Notices("DotNetNotices"),
            IsReadOnly = true, TextWrapping = TextWrapping.Wrap,
            VerticalScrollBarVisibility = ScrollBarVisibility.Auto
        });
        dialog.ShowDialog();
    }

    Border SourceCard(Source source)
    {
        var row = new DockPanel();
        SettingsIcon(row, source.Kind switch { "Plex" => "\uE8B2", "M3U" => "\uE8FD", _ => "\uE7F4" });
        var controls = Row();
        DockPanel.SetDock(controls, Dock.Right);
        row.Children.Add(controls);
        bool loading = refreshingId == source.Id;
        if (loading)
        {
            var cancel = ButtonFor("Cancel refresh", () => sourceOperation?.Cancel());
            cancel.IsEnabled = !savingSource;
            controls.Children.Add(cancel);
        }
        else
        {
            controls.IsEnabled = sourceOperation == null;
            controls.Children.Add(ButtonFor("Refresh", async () => await RefreshSource(source, false)));
            controls.Children.Add(ButtonFor(source.Kind == "Plex" ? "Profile & connection" : "Edit", () => EditSource(source)));
            var remove = ButtonFor("\uE74D", () => RemoveSource(source), "Glyph", "Remove provider");
            remove.Foreground = Danger;
            AutomationProperties.SetName(remove, "Remove " + source.Name);
            controls.Children.Add(remove);
        }

        var info = new StackPanel { Margin = new Thickness(0, 0, 14, 0) };
        info.Children.Add(Label(source.Name, 17, White, true));
        string summary = source.PlexProfile.Length > 0 ? $"Plex   ·   {source.PlexProfile}" : SourceKind(source.Kind);
        if (libraries.TryGetValue(source.Id, out var library))
        {
            if (library.Channels.Count != 0) summary += $"   ·   {library.Channels.Count:N0} channels";
            if (library.Films.Count != 0) summary += $"   ·   {library.Films.Count:N0} films";
            if (library.Series.Count != 0) summary += $"   ·   {library.Series.Count:N0} series";
        }
        info.Children.Add(Label(summary, 14, Muted));
        string last = source.Updated == default ? "Awaiting first refresh" : $"Updated {source.Updated.ToLocalTime():d MMM yyyy, HH:mm}";
        info.Children.Add(Label(loading ? "Refreshing…" : last, 13, loading ? Mint : Muted));
        if (!loading && source.NeedsAttention)
        {
            string warning = sourceErrors.GetValueOrDefault(source.Id) ?? library?.Warnings.FirstOrDefault()
                ?? "Check the provider details and refresh again.";
            info.Children.Add(Text(warning, 13, Attention));
        }
        row.Children.Add(info);
        return SettingsCard(row);
    }

    void EditSource(Source? existing = null, string kindToAdd = "Xtream")
    {
        if (existing != null && SourceBusy(existing)) return;
        if (!ready || sourceOperation != null)
        {
            Toast("Wait for the current library update to finish.");
            return;
        }
        bool first = prefs.Sources.Count == 0;
        bool linkedProfile = existing?.PlexProfileId.Length > 0;
        var source = existing?.Copy() ?? new Source { Kind = kindToAdd };
        var dialog = Dialog(existing == null ? "Add provider" : "Edit provider", 570, 620, out var body);
        var fullHeight = dialog.Height;
        var layout = new DockPanel();
        body.Children.Add(layout);
        var buttons = Row();
        buttons.HorizontalAlignment = HorizontalAlignment.Right;
        buttons.Margin = new Thickness(0, 10, 0, 0);
        var cancel = ButtonFor("Cancel", () => dialog.Close(), "Flat");
        var confirm = new Button
        {
            Content = existing == null ? "Connect and import" : "Save and refresh",
            IsDefault = true,
            Style = (Style)FindResource("Primary"),
            Margin = new Thickness(0, 0, 6, 0)
        };
        buttons.Children.Add(cancel);
        buttons.Children.Add(confirm);
        DockPanel.SetDock(buttons, Dock.Bottom);
        layout.Children.Add(buttons);
        var feedback = Text("Your connection details are encrypted on this PC.", 13);
        feedback.Margin = new Thickness(0, 10, 0, 0);
        DockPanel.SetDock(feedback, Dock.Bottom);
        layout.Children.Add(feedback);

        var form = new StackPanel { Margin = new Thickness(0, 0, 6, 0) };
        layout.Children.Add(new ScrollViewer { Content = form, VerticalScrollBarVisibility = ScrollBarVisibility.Auto });
        var types = new System.Windows.Controls.Primitives.UniformGrid { Rows = 1, Columns = 3, Margin = new Thickness(0, 0, 0, 6) };
        form.Children.Add(types);
        var hint = Text("", 13);
        form.Children.Add(hint);

        static StackPanel Field(string caption, Control control)
        {
            var panel = new StackPanel { Margin = new Thickness(0, 0, 0, 10) };
            var heading = Label(caption, 13, White, true);
            heading.Margin = new Thickness(0, 0, 0, 5);
            panel.Children.Add(heading);
            AutomationProperties.SetName(control, caption);
            control.FontSize = 14;
            control.VerticalContentAlignment = VerticalAlignment.Center;
            control.Height = 38;
            if (control is PasswordBox secret)
            {
                secret.Background = Brushes.Transparent;
                secret.Foreground = White;
                secret.BorderThickness = default;
                secret.CaretBrush = Mint;
                secret.Padding = new Thickness(9, 0, 9, 0);
                secret.Height = 36;
                var frame = new Border
                {
                    Child = secret,
                    CornerRadius = new CornerRadius(6),
                    Background = BrushOf("#111C27"),
                    BorderBrush = BrushOf("#2C3E4D"),
                    BorderThickness = new Thickness(1)
                };
                secret.GotKeyboardFocus += (_, _) => frame.BorderBrush = Mint;
                secret.LostKeyboardFocus += (_, _) => frame.BorderBrush = BrushOf("#2C3E4D");
                panel.Children.Add(frame);
            }
            else panel.Children.Add(control);
            return panel;
        }

        var name = new TextBox { Text = source.Name, MaxLength = 80 };
        var server = new TextBox { Text = linkedProfile || source.Kind == "M3U" ? "" : source.Url };
        var playlist = new PasswordBox { Password = source.Kind == "M3U" ? source.Url : "" };
        var user = new TextBox { Text = source.Username };
        var password = new PasswordBox { Password = source.Kind == "Xtream" ? source.Password : "" };
        var plexToken = new PasswordBox { Password = !linkedProfile && source.Kind == "Plex" ? source.Password : "" };
        if (existing?.Kind == "Plex" && !linkedProfile)
            server.TextChanged += (_, _) => plexToken.Clear();
        var guide = new PasswordBox { Password = source.GuideUrl };
        var agent = new TextBox { Text = source.UserAgent, MaxLength = 256 };
        var plexCard = new StackPanel();
        var plexPanel = new StackPanel();
        var accountCard = SettingsCard(plexCard);
        plexPanel.Children.Add(accountCard);
        form.Children.Add(plexPanel);
        var nameField = Field("Provider name (optional)", name);
        form.Children.Add(nameField);
        var serverField = Field("Server address", server);
        var playlistField = Field("Playlist URL", playlist);
        var credentials = new System.Windows.Controls.Primitives.UniformGrid { Columns = 2 };
        NameScope.SetNameScope(dialog, new NameScope());
        dialog.RegisterName("ProviderUsername", user);
        dialog.RegisterName("ProviderPassword", password);
        dialog.RegisterName("ProviderToken", plexToken);
        dialog.RegisterName("ProviderConfirm", confirm);
        var usernameField = Field("Username", user);
        var passwordField = Field("Password", password);
        usernameField.Margin = new Thickness(0, 0, 5, 10);
        passwordField.Margin = new Thickness(5, 0, 0, 10);
        credentials.Children.Add(usernameField);
        credentials.Children.Add(passwordField);
        var tokenField = Field("Plex access token", plexToken);
        var guideField = Field("XMLTV guide URL (optional)", guide);
        form.Children.Add(serverField);
        form.Children.Add(playlistField);
        form.Children.Add(credentials);
        form.Children.Add(tokenField);
        form.Children.Add(guideField);
        var agentField = Field("User agent (optional)", agent);
        form.Children.Add(agentField);

        bool manualPlex = false;
        var manualChoice = new Button { Style = (Style)FindResource("Flat") };
        manualChoice.HorizontalAlignment = HorizontalAlignment.Left;
        manualChoice.Foreground = Mint;
        var plexTitle = Row();
        var chevron = Icon("\uE76C", 19);
        chevron.Foreground = BrushOf("#E9A921");
        chevron.Margin = new Thickness(0, 0, 8, 0);
        plexTitle.Children.Add(chevron);
        plexTitle.Children.Add(Label(linkedProfile ? existing!.PlexProfile : "Connect your Plex account", 18, White, true));
        plexCard.Children.Add(plexTitle);
        if (existing != null) plexCard.Children.Add(Text(existing.Name, 14, Mint));
        var instructions = new StackPanel { Margin = new Thickness(0, 12, 0, 2) };
        string[] steps = ["Approve Telly Ho! in your browser.", "Choose a profile and enter its PIN if asked.", "Select a server to import your films and series."];
        for (int index = 0; index < steps.Length; index++)
        {
            var line = new DockPanel { Margin = new Thickness(0, 5, 0, 5) };
            var digit = Label((index + 1).ToString(), 12, Mint, true);
            digit.HorizontalAlignment = HorizontalAlignment.Center;
            line.Children.Add(new Border { Background = Active, CornerRadius = new CornerRadius(12), Width = 24, Height = 24, Child = digit });
            var description = Text(steps[index], 14, White);
            description.Margin = new Thickness(12, 0, 0, 0);
            line.Children.Add(description);
            instructions.Children.Add(line);
        }
        if (existing != null)
            instructions.Children.Add(Text("This connection is replaced only after a successful import. Changing profile clears this connection’s local viewing progress.", 13));
        plexCard.Children.Add(instructions);
        if (!linkedProfile) plexPanel.Children.Add(manualChoice);
        manualChoice.Click += (_, _) =>
        {
            manualPlex = !manualPlex;
            SelectType("Plex");
        };

        void SelectType(string kind)
        {
            if (source.Kind != kind) server.Clear();
            source.Kind = kind;
            foreach (Button button in types.Children) Highlight(button, button.Tag as string == kind);
            bool plex = kind == "Plex";
            bool browser = plex && !manualPlex;
            if (dialog.WindowState == WindowState.Normal)
            {
                double height = browser ? (existing == null ? 465 : 520) : fullHeight;
                // Keep the tabs stationary as the shorter sign-in panel replaces the form.
                dialog.Height = Math.Min(fullHeight, height);
            }
            feedback.Text = browser ? "Plex handles your password. Your profile PIN isn’t saved." : "Your connection details are encrypted on this PC.";
            feedback.Foreground = Muted;
            accountCard.Visibility = browser ? Visibility.Visible : Visibility.Collapsed;
            plexPanel.Visibility = plex ? Visibility.Visible : Visibility.Collapsed;
            manualChoice.Content = manualPlex ? "Use Plex sign-in" : "Use server address and token instead";
            confirm.Content = browser ? "Sign in with Plex" : existing == null ? "Connect and import" : "Save and refresh";
            nameField.Visibility = agentField.Visibility = browser ? Visibility.Collapsed : Visibility.Visible;
            serverField.Visibility = kind == "M3U" || browser ? Visibility.Collapsed : Visibility.Visible;
            playlistField.Visibility = kind == "M3U" ? Visibility.Visible : Visibility.Collapsed;
            credentials.Visibility = kind == "Xtream" ? Visibility.Visible : Visibility.Collapsed;
            tokenField.Visibility = plex && manualPlex ? Visibility.Visible : Visibility.Collapsed;
            guideField.Visibility = kind == "Plex" ? Visibility.Collapsed : Visibility.Visible;
            hint.Text = kind switch
            {
                "Xtream" => "Include http:// or https:// and the port. The TV guide loads automatically.",
                "M3U" => "Paste the full HTTP or HTTPS playlist link. Private links are masked.",
                _ => manualPlex ? "Enter your server address and token." : "Sign in once to find your shared and personal libraries."
            };
        }
        foreach (string kind in new[] { "Xtream", "M3U", "Plex" })
        {
            var choice = ButtonFor(SourceKind(kind), () => SelectType(kind));
            choice.Tag = kind;
            dialog.RegisterName(kind + "Tab", choice);
            choice.IsEnabled = existing == null || existing.Kind == kind;
            types.Children.Add(choice);
        }
        SelectType(source.Kind);
        dialog.ContentRendered += (_, _) => { if (source.Kind == "Plex") confirm.Focus(); else name.Focus(); };
        dialog.Closing += (_, e) =>
        {
            if (sourceOperation == null || closing) return;
            e.Cancel = true;
            if (!savingSource) sourceOperation.Cancel();
        };
        confirm.Click += async (_, _) =>
        {
            if (source.Kind == "Plex" && !manualPlex)
            {
                var linked = SignInToPlex(dialog, existing);
                if (linked == null) return;
                if (existing?.PlexProfileId == linked.PlexProfileId && existing.PlexServerId == linked.PlexServerId)
                    linked.PlexDeniedDownloadSections = existing.PlexDeniedDownloadSections;
                source = linked;
            }
            else
            {
                // Use a clean draft after switching provider types. Never reuse a browser token in a manual connection.
                source = new Source
                {
                    Id = existing?.Id ?? Guid.NewGuid().ToString("N"),
                    Kind = source.Kind,
                    Url = (source.Kind == "M3U" ? playlist.Password : server.Text).Trim(),
                    Password = source.Kind switch { "Plex" => plexToken.Password.Trim(), "Xtream" => password.Password, _ => "" },
                    Username = source.Kind == "Xtream" ? user.Text.Trim() : "",
                    GuideUrl = source.Kind == "Plex" ? "" : guide.Password.Trim(),
                    UserAgent = agent.Text.Trim()
                };
                if (ProviderHttp.IsWebUrl(source.Url)) source.Name = name.Text.Trim() == "" ? new Uri(source.Url).Host : name.Text.Trim();
            }
            feedback.Foreground = Attention;
            if (!ProviderHttp.IsWebUrl(source.Url))
            {
                feedback.Text = "Enter a complete HTTP or HTTPS address.";
                return;
            }
            if (source.GuideUrl != "" && !ProviderHttp.IsWebUrl(source.GuideUrl))
            {
                feedback.Text = "Enter a full HTTP or HTTPS address for the XMLTV guide.";
                return;
            }
            form.IsEnabled = confirm.IsEnabled = false;
            feedback.Foreground = Mint;
            var error = await ImportSource(source, text =>
            {
                feedback.Text = text;
                cancel.IsEnabled = !savingSource;
            });
            if (closing) return;
            if (error == null)
            {
                dialog.DialogResult = true;
                return;
            }
            feedback.Foreground = Attention;
            feedback.Text = error;
            form.IsEnabled = confirm.IsEnabled = cancel.IsEnabled = true;
        };

        editingSource = true;
        try
        {
            if (dialog.ShowDialog() == true)
            {
                if (first) Navigate(InitialPage());
                else if (view == "Settings") Settings();
                else if (view is "Films" or "Series") Navigate(view);
                Toast(source.NeedsAttention ? "Imported with warnings. Check Settings for details." : "Provider updated");
            }
        }
        finally { editingSource = false; }
    }

    async Task<string?> ImportSource(Source source, Action<string>? feedback = null)
    {
        if (sourceOperation != null) return "A provider update is already running.";
        using var operation = CancellationTokenSource.CreateLinkedTokenSource(lifetime.Token);
        sourceOperation = operation;
        refreshingId = source.Id;
        void Report(string message)
        {
            job = $"{source.Name}   ·   {message}";
            RefreshStatus();
            feedback?.Invoke(message);
        }
        Report("Connecting…");
        if (view == "Settings" && !editingSource) Settings();
        try
        {
            var progress = new Progress<string>(message =>
            {
                if (sourceOperation == operation && !savingSource && !closing) Report(message);
            });
            var fresh = await Providers.ImportAsync(source, progress, operation.Token);
            libraries.TryGetValue(source.Id, out var old);
            var previous = SourceFor(source.Id);
            bool sameProfile = previous != null && source.Kind == "Plex" && previous.Kind == "Plex"
                && source.PlexProfileId.Length > 0 && source.PlexServerId.Length > 0
                && previous.PlexProfileId == source.PlexProfileId && previous.PlexServerId == source.PlexServerId;
            bool sameAccount = previous != null && previous.Kind == source.Kind && previous.Url == source.Url
                && previous.Username == source.Username && previous.Password == source.Password
                && previous.PlexProfileId == source.PlexProfileId && previous.PlexServerId == source.PlexServerId;
            operation.Token.ThrowIfCancellationRequested();
            savingSource = true;
            Report("Saving your library…");
            if (view == "Settings" && !editingSource) Settings();
            await Task.Run(() =>
            {
                if (old != null && sameAccount)
                {
                    if (source.Kind == "Xtream")
                    {
                        void KeepIfEmpty(string section, int currentCount, int previousCount)
                        {
                            if (currentCount != 0 || previousCount == 0 || fresh.FailedSections.Contains(section)) return;
                            fresh.FailedSections.Add(section);
                            fresh.Warnings.Add($"The provider returned no {section}. Your previous {section} were kept.");
                        }
                        KeepIfEmpty("channels", fresh.Channels.Count, old.Channels.Count);
                        KeepIfEmpty("films", fresh.Films.Count, old.Films.Count);
                        KeepIfEmpty("series", fresh.Series.Count, old.Series.Count);
                    }
                    LibraryState.Preserve(fresh, old);
                }
                operation.Token.ThrowIfCancellationRequested();
                Storage.Save(source.Id, fresh);
            }, operation.Token);
            if (closing) return "The app is closing.";
            if (previous != null && !sameAccount)
            {
                failedDownloads.RemoveAll(x => x.Request.Source.Id == source.Id);
                foreach (var plan in prefs.Recordings.Where(p => p.SourceId == source.Id && p != activeRecording && p.Error == ""))
                    plan.Error = "Provider changed. Schedule this programme again from the updated guide.";
                RecordingsChanged();
                if (current?.SourceId == source.Id) StopPlayback();
                if (!sameProfile) prefs.History.RemoveAll(h => h.Item.SourceId == source.Id);
                else
                {
                    // Re-authorising can rotate the token or the server address. Resume by ID only.
                    foreach (var entry in prefs.History.Where(h => h.Item.SourceId == source.Id))
                    {
                        entry.Item.Url = "";
                        entry.Item.Poster = "";
                    }
                }
            }
            if (prefs.Sources.Count == 0)
            {
                ForgetSourceState("demo");
                prefs.Pinned.Clear();
                prefs.GroupOrder.Clear();
                prefs.Group = "";
                prefs.ReplayOnly = false;
                GroupQuery.Clear();
            }
            source.Updated = DateTimeOffset.UtcNow;
            source.NeedsAttention = fresh.Warnings.Count != 0;
            sourceErrors.Remove(source.Id);
            libraries[source.Id] = fresh;
            int index = prefs.Sources.FindIndex(item => item.Id == source.Id);
            if (index < 0) prefs.Sources.Add(source);
            else prefs.Sources[index] = source;
            Rebuild();
            if (view == "Offline") Downloads();
            Save();
            return null;
        }
        catch (OperationCanceledException) { return RefreshCancelled; }
        catch (ProviderException error) { return error.Message; }
        catch (Exception) { return "Could not update this library. Check the connection and free storage on this PC."; }
        finally
        {
            sourceOperation = null;
            savingSource = false;
            refreshingId = job = "";
            if (!closing) RefreshStatus();
        }
    }

    async Task RefreshSource(Source source, bool automatic)
    {
        if (sourceOperation != null || editingSource || closing) return;
        string? error = await ImportSource(source.Copy());
        if (closing) return;
        if (error != RefreshCancelled) lastAttempts[source.Id] = DateTimeOffset.UtcNow;
        if (error != null && error != RefreshCancelled)
        {
            source.NeedsAttention = true;
            sourceErrors[source.Id] = error;
            Save();
            RefreshStatus();
        }
        if (view == "Settings") Settings();
        if (!automatic) Toast(error ?? (SourceFor(source.Id)?.NeedsAttention == true ? "Updated with warnings." : "Provider refreshed"));
    }

    async Task AutoUpdate()
    {
        foreach (var source in prefs.Sources.ToArray())
        {
            if (!prefs.AutoRefresh || closing || editingSource || sourceOperation != null) return;
            var cutoff = DateTimeOffset.UtcNow.AddDays(-1);
            if (source.Updated <= cutoff && lastAttempts.GetValueOrDefault(source.Id) <= cutoff)
                await RefreshSource(source, true);
        }
    }

    void ForgetSourceState(string id)
    {
        if (current?.SourceId == id) StopPlayback();
        prefs.Favourites.RemoveAll(f => f.Source == id);
        prefs.Recent.RemoveAll(key => key.StartsWith(id + ":", StringComparison.Ordinal));
        prefs.Reminders.RemoveAll(r => r.ChannelId.StartsWith(id + ":", StringComparison.Ordinal));
        prefs.History.RemoveAll(entry => entry.Item.SourceId == id);
    }

    void RemoveSource(Source source)
    {
        if (sourceOperation != null || editingSource || SourceBusy(source)) return;
        var dialog = Dialog("Remove provider?", 490, 285, out var body);
        var stack = new StackPanel();
        stack.Children.Add(Label(source.Name, 17, White, true));
        stack.Children.Add(Text("This removes its connection, library, favourites, reminders, schedules and viewing history from this PC. " +
            (source.Kind == "Plex" ? "Saved Plex videos need this profile and server to play again." : "Offline videos stay saved.")));
        var buttons = Row();
        buttons.Margin = new Thickness(0, 12, 0, 0);
        buttons.HorizontalAlignment = HorizontalAlignment.Right;
        buttons.Children.Add(ButtonFor("Cancel", () => dialog.Close(), "Flat"));
        var remove = ButtonFor("Remove provider", () => dialog.DialogResult = true);
        remove.Foreground = Danger;
        buttons.Children.Add(remove);
        stack.Children.Add(buttons);
        body.Children.Add(stack);
        editingSource = true;
        try
        {
            if (dialog.ShowDialog() != true) return;
            try { Storage.Remove(source.Id); }
            catch (Exception)
            {
                Toast("Windows could not remove that library. Check your storage permissions.");
                return;
            }
            ForgetSourceState(source.Id);
            failedDownloads.RemoveAll(x => x.Request.Source.Id == source.Id);
            prefs.Recordings.RemoveAll(plan => plan.SourceId == source.Id);
            RecordingsChanged();
            prefs.Sources.Remove(source);
            libraries.Remove(source.Id);
            sourceErrors.Remove(source.Id);
            lastAttempts.Remove(source.Id);
            Rebuild();
            Save();
            Settings();
            Toast("Provider removed");
        }
        finally { editingSource = false; }
    }
}
