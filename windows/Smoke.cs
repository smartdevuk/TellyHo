
using System.IO;
using System.Net;
using System.Net.Http;
using System.Net.Sockets;
using System.Text;
using System.Windows;
using System.Windows.Controls;
using System.Windows.Input;
using System.Windows.Media;
using System.Windows.Media.Imaging;
namespace TellyHo;

public partial class Shell
{
    // Loopback only. Exercise the actual Windows HTTP client and decoder with our bundled clip.
    static async Task ServeFixture(TcpListener server, byte[] clip, CancellationToken cancel)
    {
        while (!cancel.IsCancellationRequested)
        {
            using var client = await server.AcceptTcpClientAsync(cancel);
            try
            {
                using var stream = client.GetStream();
                using var input = new StreamReader(stream, Encoding.ASCII, false, 1024, true);
                var request = (await input.ReadLineAsync(cancel))?.Split(' ');
                if (request == null || request.Length != 3) continue;
                int start = 0;
                bool range = false;
                while (await input.ReadLineAsync(cancel) is { Length: > 0 } header)
                {
                    if (header.StartsWith("Range: bytes=", StringComparison.OrdinalIgnoreCase))
                        range = int.TryParse(header[13..].Split('-')[0], out start);
                }
                string path = request[1];
                string now = DateTime.UtcNow.AddMinutes(-20).ToString("yyyyMMddHHmmss");
                string then = DateTime.UtcNow.AddMinutes(40).ToString("yyyyMMddHHmmss");
                string? reply = path switch
                {
                    _ when path.StartsWith("/movie/") || path.StartsWith("/live/") => null,
                    _ when path.StartsWith("/xmltv.php") => $"<tv><programme channel='star' start='{now} +0000' stop='{then} +0000'><title>Aurora</title></programme></tv>",
                    _ when path.Contains("_categories") => """[{"category_id":"1","category_name":"Sky"}]""",
                    _ when path.Contains("get_live_streams") => """[{"stream_id":1,"name":"North Star","epg_channel_id":"star","category_id":"1"}]""",
                    _ when path.Contains("get_vod_streams") => """[{"stream_id":2,"name":"Aurora","container_extension":"mp4"}]""",
                    _ when path.Contains("get_series") => "[]",
                    _ => """{"user_info":{"auth":1,"status":"Active"},"server_info":{"timezone":"UTC"}}"""
                };
                var bytes = reply == null ? clip : Encoding.UTF8.GetBytes(reply);
                if (start < 0 || start >= bytes.Length) continue;
                string partial = range ? $"Content-Range: bytes {start}-{bytes.Length - 1}/{bytes.Length}\r\n" : "";
                string status = range ? "206 Partial Content" : "200 OK";
                string type = reply == null ? "video/mp4" : "text/plain";
                var headers = $"HTTP/1.1 {status}\r\n{partial}Accept-Ranges: bytes\r\nContent-Type: {type}\r\nContent-Length: {bytes.Length - start}\r\nConnection: close\r\n\r\n";
                await stream.WriteAsync(Encoding.ASCII.GetBytes(headers), cancel);
                if (request[0] != "HEAD") await stream.WriteAsync(bytes.AsMemory(start), cancel);
            }
            catch (IOException) { /* The player can abandon a range request when seeking. */ }
        }
    }

    sealed class PlexFixture : HttpMessageHandler
    {
        protected override Task<HttpResponseMessage> SendAsync(HttpRequestMessage request, CancellationToken token)
        {
            var body = request.RequestUri!.AbsolutePath switch
            {
                "/api/v2/pins" => """{"id":42,"code":"example"}""",
                "/api/v2/pins/42" => """{"authToken":"sample-approval"}""",
                "/api/v2/user" => """{"id":12,"home":true}""",
                "/api/v2/home/users" => """
                    {"users":[{"id":12,"title":"Sam","uuid":"sam","protected":true,"admin":true},
                              {"id":14,"title":"Alex","uuid":"alex","restricted":true}]}
                    """,
                "/api/v2/home/users/sam/switch" when request.RequestUri.Query.EndsWith("pin=0123") =>
                    """{"authToken":"sample-viewer"}""",
                "/api/v2/resources" => """
                    [{"provides":"server","name":"Living room","clientIdentifier":"sample","accessToken":"media-only",
                    "owned":true,"connections":[{"uri":"https://sample.plex.direct:32400","local":true}]}]
                    """,
                "/identity" => """{"MediaContainer":{"machineIdentifier":"sample"}}""",
                _ => throw new InvalidOperationException("Unexpected Plex fixture request.")
            };
            return Task.FromResult(new HttpResponseMessage(HttpStatusCode.OK) { Content = new StringContent(body) });
        }
    }

    async Task RunSmoke()
    {
        void Check(bool condition, string operation)
        {
            File.AppendAllText(Path.Combine(Storage.Root, "checks.log"), operation + (condition ? " OK" : " FAILED") + "\n");
            if (!condition) throw new Exception(operation);
        }
        async Task Capture(string name, FrameworkElement? target = null)
        {
            await Task.Delay(340);
            target ??= Root;
            target.UpdateLayout();
            var bitmap = new RenderTargetBitmap((int)target.ActualWidth, (int)target.ActualHeight, 96, 96, PixelFormats.Pbgra32);
            bitmap.Render(target);
            var encoder = new PngBitmapEncoder();
            encoder.Frames.Add(BitmapFrame.Create(bitmap));
            using var stream = File.Create(Path.Combine(Storage.Root, name + ".png"));
            encoder.Save(stream);
        }
        try
        {
            Check(view == "Welcome" && prefs.Sources.Count == 0 && libraries.Count == 0 && channels.Count == 0
                && films.Count == 0 && series.Count == 0, "first launch goes straight to providers");
            await Capture("Welcome");
            Width = 940; Height = 570;
            await Capture("WelcomeSmall");
            Width = 1366; Height = 830;
            static void Click(Window parent, string name) =>
                ((Button)parent.FindName(name)).RaiseEvent(new RoutedEventArgs(Button.ClickEvent));
            async Task PanelCheck(string name, Action show, Action<Window>? inspect = null)
            {
                async Task CheckWindow()
                {
                    await Task.Delay(380);
                    var popup = OwnedWindows.OfType<Window>().FirstOrDefault();
                    if (popup == null) return;
                    try
                    {
                        inspect?.Invoke(popup);
                        await Capture(name, (FrameworkElement)popup.Content);
                    }
                    finally { popup.Close(); }
                }
                var check = CheckWindow();
                show();
                await check;
                Check(File.Exists(Path.Combine(Storage.Root, name + ".png")), name);
            }
            void ChooseProvider(string kind)
            {
                var host = (StackPanel)Page.Children.OfType<ScrollViewer>().Single().Content;
                host.Children.OfType<Button>().Single(b => System.Windows.Automation.AutomationProperties.GetAutomationId(b) == "Connect" + kind)
                    .RaiseEvent(new RoutedEventArgs(Button.ClickEvent));
            }
            await PanelCheck("Connect", () => ChooseProvider("Xtream"), popup =>
            {
                var user = (FrameworkElement)popup.FindName("ProviderUsername");
                var password = (FrameworkElement)((FrameworkElement)popup.FindName("ProviderPassword")).Parent;
                Check(user.IsVisible && password.IsVisible && Math.Abs(user.ActualHeight - password.ActualHeight) < 1 &&
                    Math.Abs(user.TranslatePoint(default, popup).Y - password.TranslatePoint(default, popup).Y) < 1, "credential alignment");
            });
            await PanelCheck("Playlist", () => ChooseProvider("M3U"), popup =>
            {
                Check(!((FrameworkElement)popup.FindName("ProviderUsername")).IsVisible &&
                      !((FrameworkElement)popup.FindName("ProviderToken")).IsVisible, "M3U from welcome");
            });
            await PanelCheck("Plex", () => ChooseProvider("Plex"), popup =>
            {
                popup.UpdateLayout();
                Check((string)((Button)popup.FindName("ProviderConfirm")).Content == "Sign in with Plex" &&
                    !((FrameworkElement)popup.FindName("ProviderToken")).IsVisible, "browser sign-in by default");
            });
            Check(view == "Welcome" && !prefs.Sources.Any(), "dismiss setup without importing");
            string sample = Path.Combine(Storage.Root, "Signal-1.mp4");
            await using (var output = File.Create(sample))
            await using (var video = typeof(App).Assembly.GetManifestResourceStream("Signal")!)
                await video.CopyToAsync(output);
            prefs.Sources.Add(new Source { Id = "fixture", Name = "Studio", Updated = DateTimeOffset.UtcNow });
            libraries["fixture"] = FixtureLibrary.Create(DateTimeOffset.Now, sample);
            Rebuild();
            Navigate("Guide");
            Check(channels.Count == 24, "isolated guide");
            await Capture("Guide");
            var selection = Guide.SelectedChannel;
            Guide.ZoomTo(140);
            var cursor = Guide.CursorTime;
            var large = Enumerable.Range(1, 13000).Select(i => new Channel
            {
                Id = i.ToString(),
                Name = "Station " + i,
                Group = "Group " + (i % 232),
                Shows = i % 17 == 0 ? [] : channels[i % 24].Shows
            }).ToList();
            Guide.SetChannels(large);
            Guide.GoTo(cursor);
            void Press(System.Windows.Input.Key key)
            {
                var args = new System.Windows.Input.KeyEventArgs(System.Windows.Input.Keyboard.PrimaryDevice,
                    PresentationSource.FromVisual(Guide)!, Environment.TickCount, key)
                { RoutedEvent = System.Windows.Input.Keyboard.KeyDownEvent };
                Guide.RaiseEvent(args);
            }
            Press(System.Windows.Input.Key.Right);
            var future = Guide.CursorTime;
            for (int i = 0; i < 60; i++) Press(System.Windows.Input.Key.Down);
            Check(future > cursor && Guide.CursorTime == future && Guide.SelectedChannel == large[60], "vertical guide focus through gaps");
            Press(System.Windows.Input.Key.End);
            Check(Guide.SelectedChannel == large[^1], "last of 13000 channels");
            Press(System.Windows.Input.Key.Home);
            Check(Math.Abs((Guide.CursorTime - DateTimeOffset.Now).TotalSeconds) < 2, "return to now");
            Guide.ZoomTo(100);
            Guide.SetChannels(channels, selection?.Id);
            var catalog = FixtureLibrary.Create(DateTimeOffset.Now);
            catalog.Channels[1].Shows = catalog.Channels[0].Shows;
            Storage.Save("fixture", catalog);
            var restored = Storage.Load<Library>("fixture");
            Check(restored.Channels.Count == 24 && restored.Channels[1].Shows == restored.Channels[0].Shows, "shared schedule cache");
            using (var web = new HttpClient(new PlexFixture()))
            {
                bool browser = false;
                var client = new PlexSignInClient("test", web);
                async Task ExercisePlex()
                {
                    await Task.Delay(500);
                    var popup = OwnedWindows.OfType<Window>().Single(w => w.Title == "Connect Plex");
                    try
                    {
                        var actions = (StackPanel)popup.FindName("PlexActions");
                        var buttons = actions.Children.OfType<Button>();
                        for (int i = 0; i < 40 && buttons.All(b => b.Content is not DockPanel); i++) await Task.Delay(100);
                        Check(browser && buttons.Count(b => b.Content is DockPanel) == 2, "Plex Home picker");
                        await Capture("Profiles", (FrameworkElement)popup.Content);
                        buttons.First().RaiseEvent(new RoutedEventArgs(Button.ClickEvent));
                        var pin = actions.Children.OfType<PasswordBox>().Single();
                        pin.Password = "012";
                        Check(!buttons.First().IsEnabled, "short PIN blocked");
                        pin.Password += "3";
                        await Capture("Pin", (FrameworkElement)popup.Content);
                        buttons.First().RaiseEvent(new RoutedEventArgs(Button.ClickEvent));
                        await Capture("Servers", (FrameworkElement)popup.Content);
                        Check(pin.Password.Length == 0 && buttons.First().Content is DockPanel, "PIN cleared and server listed");
                        buttons.First().RaiseEvent(new RoutedEventArgs(Button.ClickEvent));
                        for (int i = 0; i < 10 && popup.IsVisible; i++) await Task.Delay(50);
                    }
                    finally { if (popup.IsVisible) popup.Close(); }
                }
                var exercise = ExercisePlex();
                var connection = SignInToPlex(this, client: client, launch: url => browser = new Uri(url).Host == "app.plex.tv");
                await exercise;
                Check(connection is { PlexServerId: "sample", PlexProfileId: "12", Password: "media-only" }, "Plex linked to selected profile");
            }
            await PanelCheck("Search", Search);
            await PanelCheck("Organise", ManageFavourites, popup =>
            {
                var groups = (ListBox)popup.FindName("OrganiseGroups");
                var available = (ListBox)popup.FindName("OrganiseChannels");
                var order = (ListBox)popup.FindName("OrganiseFavourites");
                groups.SelectedIndex = 1;
                Click(popup, "OrganiseAddGroup");
                Check(order.Items.Count == available.Items.Count && order.Items.Count > 1, "stage group");
                var first = order.Items[0];
                order.SelectedIndex = 0;
                ((TextBox)popup.FindName("OrganisePosition")).Text = "2";
                Click(popup, "OrganiseMove");
                Check(((OrganiseSlot)order.Items[1]).Station == ((OrganiseSlot)first).Station, "reposition favourite");
                groups.SelectedIndex = 2;
            });
            Check(prefs.Favourites.Count == 0, "cancel staged changes");
            await PanelCheck("Episodes", () => OpenMedia(series[1]));
            await PanelCheck("Shortcuts", Help);
            await PanelCheck("Licences", ShowSoftwareLicences);
            var originalGroups = Groups.ItemsSource;
            Groups.SelectedIndex = 1;
            Check(prefs.Group == "Sport" && Groups.ItemsSource == originalGroups && visible.Count == 3, "stable group preview");
            var sport = (Group)Groups.SelectedItem;
            var menu = GroupMenu(sport, false);
            menu.IsOpen = true;
            try
            {
                await Task.Delay(120);
                await Capture("Menu", (FrameworkElement)menu.Template.FindName("MenuSurface", menu));
            }
            finally { menu.IsOpen = false; }
            TogglePinGroup(sport);
            TogglePinGroup((Group)Groups.Items[1]);
            MoveGroup((Group)Groups.Items[1], 0);
            Save();
            Check(((Group)Groups.Items[0]).Name == sport.Name && prefs.Group == sport.Name &&
                Storage.Load<Preferences>("profile").Pinned.First() == sport.Name, "reorder pinned groups");
            SelectGroup("");
            ToggleFavourite(channels[2]);
            Check(Storage.Load<Preferences>("profile").Favourites.Count == 1, "protected favourites");
            SelectGroup(Favs);
            Check(Guide.SelectedChannel == channels[2], "filter");
            Check(!Guide.ShowFavouriteBadges && OrganiseButton.IsVisible, "favourites controls");
            Notice.Visibility = Visibility.Collapsed;
            await Capture("Favourites");
            SelectGroup("");
            Navigate("Films"); await Capture("Films");
            Navigate("Series"); await Capture("Series");
            Navigate("Offline"); await Capture("Offline");
            Navigate("Settings"); await Capture("Settings");
            Navigate("Guide");
            Width = 970; Height = 605;
            await Capture("Compact");
            await Task.Delay(1700);
            Video.Muted = true;
            PlayChannel(channels[0]);
            for (int i = 0; i < 60 && Video.PositionMs < 500 && Video.State != PlaybackState.Error; i++) await Task.Delay(150);
            Check(Video.State == PlaybackState.Playing && Video.PositionMs > 0, "VLC playing " + Video.State + " " + Video.ErrorMessage);
            var previous = Video.PositionMs;
            Display(DisplayMode.Full);
            await Task.Delay(900);
            void Shortcut(Key key) => HandleKeys(this, new KeyEventArgs(Keyboard.PrimaryDevice,
                PresentationSource.FromVisual(this)!, Environment.TickCount, key)
            { RoutedEvent = Keyboard.PreviewKeyDownEvent });
            Shortcut(Key.P);
            await Task.Delay(350);
            Check(mode == DisplayMode.Mini && Topmost, "compact playback");
            await Capture("Mini");
            Shortcut(Key.T);
            Check(!Topmost && !Storage.Load<Preferences>("profile").CompactPinned, "unpin and remember");
            Width = 240; Height = 135;
            RevealControls();
            await Capture("Small");
            Check(pin.IsVisible && exitCompact.IsVisible && ActualWidth < 242 && ActualHeight < 137 &&
                exitCompact.TranslatePoint(new Point(exitCompact.ActualWidth, 0), Root).X <= Root.ActualWidth + 1, "smallest compact controls");
            Shortcut(Key.Escape);
            Check(mode == DisplayMode.Full && !Topmost, "restore full screen");
            Display(DisplayMode.Normal);
            Shortcut(Key.P);
            await Task.Delay(250);
            Check(mode == DisplayMode.Mini && !Topmost && ActualWidth < 242, "restore compact preferences");
            Shortcut(Key.T);
            Shortcut(Key.Escape);
            Check(mode == DisplayMode.Normal && !Topmost && Width == 970, "restore normal window");
            await Task.Delay(650);
            Check(Video.PositionMs > previous && Video.State == PlaybackState.Playing, "uninterrupted full and mini");
            Check(await Video.SnapshotAsync(Path.Combine(Storage.Root, "Frame.png")), "snapshot");
            PlayChannel(channels[1]);
            PlayChannel(channels[2]);
            for (int i = 0; i < 50 && Video.PositionMs < 300; i++) await Task.Delay(150);
            Check(Video.State == PlaybackState.Playing && live == channels[2], "rapid channel switching");
            Video.Seek(10000);
            await Task.Delay(1200);
            Check(Video.PositionMs >= 9200, "seek");
            TogglePause();
            await Task.Delay(900);
            Check(Video.State == PlaybackState.Paused, "pause");
            StopPlayback();
            await Video.StopAsync();
            Check(Video.State == PlaybackState.Stopped || Video.State == PlaybackState.Idle, "stop");
            Navigate("Films");
            PlayMedia(films[0]);
            for (int i = 0; i < 50 && Video.PositionMs < 300; i++) await Task.Delay(150);
            Video.Seek(8000);
            await Task.Delay(1000);
            StopPlayback();
            Check(mode == DisplayMode.Normal && view == "Films" && prefs.History.Any(r => r.Item.Id == films[0].Id && r.Position >= 7000), "film resume and return");
            using var server = new TcpListener(IPAddress.Loopback, 0);
            server.Start();
            using var stop = new CancellationTokenSource(TimeSpan.FromSeconds(20));
            var clip = await File.ReadAllBytesAsync(Path.Combine(Storage.Root, "Signal-1.mp4"));
            var serve = Task.Run(() => ServeFixture(server, clip, stop.Token));
            var fake = new Source { Name = "Sample library", Url = "http://" + server.LocalEndpoint, Username = "sample", Password = "demo" };
            Navigate("Guide");
            libraries.Remove("fixture");
            prefs.Sources.Clear();
            prefs.Favourites.Clear();
            prefs.Favourites.Add(new Favourite("demo:2", "demo", "", "Vista", "Travel"));
            Rebuild();
            Navigate(InitialPage());
            Check(view == "Welcome", "empty library returns to setup");
            var failure = await ImportSource(fake);
            Check(failure == null && InitialPage() == "Guide" && Guide.SelectedProgramme?.Title == "Aurora" && films.Count == 1 && prefs.Favourites.Count == 0,
                "loopback import and guide " + failure);
            prefs = Storage.Load<Preferences>("profile");
            libraries[fake.Id] = Storage.Load<Library>(fake.Id);
            Rebuild();
            Navigate(InitialPage());
            Check(view == "Guide" && channels.Count == 1 && Guide.SelectedProgramme?.Title == "Aurora", "saved connection skips setup");
            PlayMedia(films[0]);
            for (int i = 0; i < 50 && Video.PositionMs < 300; ++i) await Task.Delay(120);
            Check(Video.State == PlaybackState.Playing && Video.PositionMs > 0, "loopback playback");
            StopPlayback();
            await Video.StopAsync();
            var saved = await OfflineTransfer.SaveAsync(fake, films[0], new Progress<double>(), stop.Token);
            Check(File.ReadAllBytes(Path.Combine(Storage.Downloads, saved.FileName)).SequenceEqual(clip), "offline copy byte-for-byte");
            stop.Cancel();
            try { await serve; } catch (OperationCanceledException) { }
        }
        catch (Exception e)
        {
            File.WriteAllText(Path.Combine(Storage.Root, "error.txt"), e.ToString());
            Environment.ExitCode = 1;
        }
        finally { Close(); }
    }
}
