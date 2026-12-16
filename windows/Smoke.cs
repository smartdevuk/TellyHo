
using System.IO;
using System.Net;
using System.Net.Http;
using System.Net.Sockets;
using System.Runtime.InteropServices;
using System.Text;
using System.Windows;
using System.Windows.Controls;
using System.Windows.Input;
using System.Windows.Media;
using System.Windows.Media.Imaging;
namespace TellyHo;

public partial class Shell
{
    [DllImport("user32.dll", EntryPoint = "SendMessageW")]
    static extern nint SendTestMessage(nint handle, int message, nint wParam, nint lParam);

    // Loopback only. Exercise the actual Windows HTTP client and decoder with our bundled clip.
    static async Task ServeFixture(TcpListener server, byte[] clip, CancellationToken cancel)
    {
        using var segment = typeof(App).Assembly.GetManifestResourceStream("PlaybackSegment")!;
        var transport = new byte[segment.Length];
        await segment.ReadExactlyAsync(transport, cancel);
        var liveStart = DateTime.UtcNow;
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
                    "/record.m3u8" => "#EXTM3U\n#EXT-X-VERSION:3\n#EXT-X-TARGETDURATION:9\n#EXT-X-MEDIA-SEQUENCE:0\n" +
                        string.Concat(Enumerable.Range(0, 3 + (int)(DateTime.UtcNow - liveStart).TotalSeconds / 9)
                            .Select(index => $"#EXT-X-DISCONTINUITY\n#EXTINF:9.0,\ntv.ts?{index}\n")),
                    _ when path.StartsWith("/tv.ts?") => null,
                    "/tv.m3u8" => "#EXTM3U\n#EXT-X-VERSION:3\n#EXT-X-TARGETDURATION:9\n#EXTINF:9.0,\ntv.ts\n#EXT-X-ENDLIST\n",
                    "/tv.ts" => null,
                    _ when path.StartsWith("/movie/") || path.StartsWith("/live/") || path.StartsWith("/library/parts/") => null,
                    _ when path.StartsWith("/xmltv.php") => $"<tv><programme channel='star' start='{now} +0000' stop='{then} +0000'><title>Aurora</title></programme></tv>",
                    _ when path.Contains("_categories") => """[{"category_id":"1","category_name":"Sky"}]""",
                    _ when path.Contains("get_live_streams") => """[{"stream_id":1,"name":"North Star","epg_channel_id":"star","category_id":"1"}]""",
                    _ when path.Contains("get_vod_streams") => """[{"stream_id":2,"name":"Aurora","container_extension":"mp4"}]""",
                    _ when path.Contains("get_series") => "[]",
                    _ => """{"user_info":{"auth":1,"status":"Active"},"server_info":{"timezone":"UTC"}}"""
                };
                var bytes = path.StartsWith("/tv.ts") ? transport : reply == null ? clip : Encoding.UTF8.GetBytes(reply);
                if (start < 0 || start >= bytes.Length) continue;
                string partial = range ? $"Content-Range: bytes {start}-{bytes.Length - 1}/{bytes.Length}\r\n" : "";
                string status = range ? "206 Partial Content" : "200 OK";
                string type = path switch
                {
                    "/tv.m3u8" or "/record.m3u8" => "application/vnd.apple.mpegurl",
                    _ when path.StartsWith("/tv.ts") => "video/mp2t",
                    _ => reply == null ? "video/mp4" : "text/plain"
                };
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
            // A native HwndHost isn't part of WPF's render tree. Include its current decoded frame
            // when capturing our isolated test window, without recording the user's desktop.
            if (target == Root && Video.IsVisible && Video.State == PlaybackState.Playing)
            {
                string frame = Path.Combine(Storage.Root, name + "-video.png");
                if (await Video.SnapshotAsync(frame))
                {
                    var picture = new BitmapImage(new Uri(frame));
                    var bounds = new Rect(Video.TranslatePoint(default, Root), Video.RenderSize);
                    double scale = Math.Min(bounds.Width / picture.Width, bounds.Height / picture.Height);
                    var visible = bounds;
                    if (mode == DisplayMode.Mini && Transport.IsVisible) visible.Height -= Transport.ActualHeight;
                    var video = new DrawingVisual();
                    using (var draw = video.RenderOpen())
                    {
                        draw.PushClip(new RectangleGeometry(visible));
                        draw.DrawImage(picture, new Rect(bounds.X + (bounds.Width - picture.Width * scale) / 2,
                            bounds.Y + (bounds.Height - picture.Height * scale) / 2, picture.Width * scale, picture.Height * scale));
                        draw.Pop();
                    }
                    bitmap.Render(video);
                }
            }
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
            async Task TestRecording(Channel station)
            {
                station.Url = new Uri(new Uri(station.Url), "/record.m3u8").AbsoluteUri;
                var menu = new ContextMenu();
                RecordingOption(menu, station, null);
                Check(menu.Items[0] is MenuItem { Header: "Record now…" }, "record on a channel without guide data");
                var futureShow = new Programme { Title = "Into the night", Start = DateTimeOffset.Now.AddHours(2), End = DateTimeOffset.Now.AddHours(3) };
                await PanelCheck("Schedule", () => ConfirmRecording(RecordingPlan.Create(station, futureShow, DateTimeOffset.Now)));
                Check(ScheduleRecording(RecordingPlan.Create(station, futureShow, DateTimeOffset.Now))
                    && !ScheduleRecording(RecordingPlan.Create(station, futureShow, DateTimeOffset.Now)), "schedule and reject overlapping recordings");
                prefs = Storage.Load<Preferences>("profile");
                var now = DateTimeOffset.Now;
                var plan = RecordingPlan.Create(station, new Programme { Title = "Across the Milky Way", Start = now.AddSeconds(1), End = now.AddSeconds(11) }, now);
                Check(ScheduleRecording(plan) && activeRecording == null, "schedule future recording");
                for (int i = 0; i < 20 && activeRecording == null; i++) await Task.Delay(150);
                Check(activeRecording == plan, "scheduled recording starts from timer");
                PlayChannel(station);
                for (int i = 0; i < 45 && Video.PositionMs < 300 && activeRecording != null; i++) await Task.Delay(150);
                Check(Video.State == PlaybackState.Playing && Video.PositionMs > 0 && activeRecording == plan,
                    "watch via the active recording file");
                StopPlayback();
                await Video.StopAsync();
                await recordingTask;
                Check(prefs.Offline.Count(video => video.Item.Kind == "recording") == 1 && plan.Error == "", "timed recording saved");
                var manual = RecordingPlan.Create(station, null, DateTimeOffset.Now);
                PlayChannel(station);
                Check(ScheduleRecording(manual) && activeRecording == manual, "record now on an open channel");
                for (int i = 0; i < 60 && Video.PositionMs < 300 && activeRecording != null; i++) await Task.Delay(150);
                Check(Video.State == PlaybackState.Playing && Video.PositionMs > 0 && activeRecording == manual, "record now keeps live preview");
                CancelRecording(manual);
                await recordingTask;
                StopPlayback();
                await Video.StopAsync();
                Check(prefs.Offline.Count(video => video.Item.Kind == "recording") == 2
                    && prefs.Recordings.Count == 1 && !Directory.EnumerateFiles(Storage.Downloads, "*.part").Any(), "stop early and keep the captured video");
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
            var catalogue = new Source { Id = "catalogue", Kind = "M3U", Name = "Studio", Url = "https://example.test/catalogue" };
            prefs.Sources.Add(catalogue);
            var testShow = new MediaItem { SourceId = catalogue.Id, Title = "Orbit", Key = "orbit", Id = "orbit",
                Kind = "series", Poster = "art:series", Group = "Documentary", Year = "2026",
                Description = "A voyage from our own skies to the edges of the solar system.", PlaylistEpisodes = [] };
            string[] episodeNames = ["A new horizon", "The far side", "The ice giants", "First light"];
            for (int index = 0; index < episodeNames.Length; index++)
                testShow.PlaylistEpisodes.Add(new MediaItem { Id = "sample:" + index, Title = episodeNames[index], SourceId = catalogue.Id,
                    Kind = "episode", ParentId = testShow.Id, Season = 1, Episode = index + 1, Url = catalogue.Url });
            await PanelCheck("Episodes", () => OpenMedia(testShow), popup =>
            {
                var batch = (Button)popup.FindName("SaveSeason");
                Check(batch.IsEnabled && batch.IsVisible && batch.ActualWidth > 60, "season action available for a selected episode");
            });
            prefs.Sources.Remove(catalogue);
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
            films[0].ImdbRating = 82;
            Navigate("Films"); await Capture("Films");
            static bool HasRating(DependencyObject element)
            {
                if (element is TextBlock { Text: "IMDb 8.2", IsVisible: true, ActualWidth: > 35 }) return true;
                for (int i = 0; i < VisualTreeHelper.GetChildrenCount(element); i++)
                    if (HasRating(VisualTreeHelper.GetChild(element, i))) return true;
                return false;
            }
            Check(HasRating(Page), "IMDb rating visible before opening a film");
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
            using (var process = System.Diagnostics.Process.GetCurrentProcess())
            {
                var engine = process.Modules.Cast<System.Diagnostics.ProcessModule>().Single(m => m.ModuleName == "libvlc.dll");
                Check(engine.FileName.Equals(Path.Combine(AppContext.BaseDirectory, "vlc", "libvlc.dll"),
                    StringComparison.OrdinalIgnoreCase), "playback engine loaded from app folder");
            }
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
            Width = 556; Height = 318;
            await Task.Delay(1550);
            RevealControls();
            await Capture("Pinned");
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
            Check(mode == DisplayMode.Full && Seek.IsVisible && Video.CanSeek, "full screen film controls");
            screen.RaiseEvent(new RoutedEventArgs(Button.ClickEvent));
            await Task.Delay(400);
            Check(mode == DisplayMode.Windowed && Video.IsVisible && BackToLibrary.IsVisible &&
                WindowedTitle.Text == films[0].Title && Video.State == PlaybackState.Playing, "resize button keeps film playing");
            void Pointer(int msg, double fraction, bool pressed)
            {
                var hwnd = new System.Windows.Interop.WindowInteropHelper(this).Handle;
                var coords = Seek.TranslatePoint(new Point(Seek.ActualWidth * fraction, Seek.ActualHeight / 2), this);
                var pixels = PresentationSource.FromVisual(this)!.CompositionTarget!.TransformToDevice.Transform(coords);
                SendTestMessage(hwnd, msg, pressed ? 1 : 0, ((int)pixels.Y << 16) | (int)pixels.X);
            }
            void Scrub(double from, double to)
            {
                Root.UpdateLayout();
                // Keep the actual pointer untouched. WPF ignores synthetic messages in a
                // background window unless that window has captured the mouse.
                if (!Seek.CaptureMouse()) throw new InvalidOperationException("Seek bar cannot capture input.");
                Pointer(0x200, from, false); // WM_MOUSEMOVE
                Pointer(0x201, from, true);  // WM_LBUTTONDOWN
                if (from != to) Pointer(0x200, to, true);
                if (Math.Abs(Seek.Value - Video.DurationMs * to) > 400)
                    throw new InvalidOperationException("Seek preview did not follow the pointer.");
                Pointer(0x202, to, false);   // WM_LBUTTONUP
            }
            Scrub(.5, .5);
            for (int i = 0; i < 25 && Video.PositionMs < Video.DurationMs * .45; ++i) await Task.Delay(120);
            Check(Math.Abs(Video.PositionMs - Video.DurationMs * .5) < 1900, "seek bar midpoint");
            await Capture("Windowed");
            void DoubleClickVideo() => SendTestMessage(Video.Handle, 0x203, 1, 0);
            var position = Video.PositionMs;
            DoubleClickVideo();
            Check(mode == DisplayMode.Full, "double-click restores full screen");
            DoubleClickVideo();
            await Task.Delay(500);
            Check(mode == DisplayMode.Windowed && Video.State == PlaybackState.Playing && Video.PositionMs >= position,
                "double-click keeps film and position");
            Shortcut(Key.P);
            Shortcut(Key.Escape);
            Check(mode == DisplayMode.Windowed && current == films[0] && !Topmost, "compact returns to windowed film");
            Seek.Value = 8000;
            await Task.Delay(1050);
            Check(Video.PositionMs is >= 7000 and < 10500, "slider value changes playback");
            BackToLibrary.RaiseEvent(new RoutedEventArgs(Button.ClickEvent));
            Check(mode == DisplayMode.Normal && view == "Films" && prefs.History.Any(r => r.Item.Id == films[0].Id && r.Position >= 7000), "film resume and return");
            using var server = new TcpListener(IPAddress.Loopback, 0);
            server.Start();
            using var stop = new CancellationTokenSource(TimeSpan.FromSeconds(70));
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
            channels[0].Url = fake.Url + "/tv.m3u8";
            PlayChannel(channels[0]);
            for (int i = 0; i < 60 && Video.PositionMs < 300; i++) await Task.Delay(150);
            Check(Video.State == PlaybackState.Playing && Video.PositionMs > 0 && Video.AudioTracks.Any(t => t.Id >= 0)
                && await Video.SnapshotAsync(Path.Combine(Storage.Root, "TV.png")), "HLS playback with HEVC and AC-3");
            DoubleClickVideo();
            Shortcut(Key.Escape);
            Check(mode == DisplayMode.Normal && Video.IsVisible && live == channels[0], "full screen TV returns to guide");
            StopPlayback();
            await Video.StopAsync();
            PlayMedia(films[0]);
            for (int i = 0; i < 50 && Video.PositionMs < 300; ++i) await Task.Delay(120);
            Check(Video.State == PlaybackState.Playing && Video.PositionMs > 0, "loopback playback");
            screen.RaiseEvent(new RoutedEventArgs(Button.ClickEvent));
            await Task.Delay(350);
            Check(mode == DisplayMode.Windowed && Video.IsVisible && Seek.IsVisible, "IPTV film windowed from guide");
            StopPlayback();
            await Video.StopAsync();
            var plex = new Source { Kind = "Plex", Url = fake.Url, Name = "Local Plex fixture" };
            prefs.Sources.Add(plex);
            Navigate("Films");
            PlayMedia(new MediaItem { Id = "test-film", SourceId = plex.Id, Title = "Local film",
                Url = plex.Url + "/library/parts/1/1/file.mp4?X-Plex-Token=fixture" });
            for (int i = 0; i < 50 && Video.PositionMs < 300; i++) await Task.Delay(120);
            Check(Video.State == PlaybackState.Playing && Seek.IsVisible, "seekable Plex-style HTTP stream");
            DoubleClickVideo();
            await Task.Delay(350);
            Scrub(.35, .7);
            for (int i = 0; i < 25 && Video.PositionMs < Video.DurationMs * .65; ++i) await Task.Delay(120);
            Check(mode == DisplayMode.Windowed && Math.Abs(Video.PositionMs - Video.DurationMs * .7) < 2000,
                "HTTP seek after leaving full screen");
            Scrub(.7, .2);
            for (int i = 0; i < 25 && Video.PositionMs > Video.DurationMs * .35; ++i) await Task.Delay(120);
            Check(Math.Abs(Video.PositionMs - Video.DurationMs * .2) < 2000, "HTTP seek backwards");
            StopPlayback();
            await Video.StopAsync();
            var episode = new MediaItem { Id = fake.Id + ":episode:1", SourceId = fake.Id, Kind = "episode",
                Title = "A new horizon", Season = 1, Episode = 1, Url = films[0].Url };
            var bad = new MediaItem { Id = "invalid", SourceId = fake.Id, Title = "Broken file", Url = fake.Url + "/tv.m3u8" };
            QueueDownloads([films[0], films[0]]);
            QueueDownloads([bad, episode], "Orbit");
            Download(films[0]);
            Check(queue.Count == 3 && DownloadingIptv, "queue reserves one provider slot and prevents duplicates");
            Navigate("Offline");
            await downloadPump;
            Check(failedDownloads.Count == 1 && failedDownloads[0].Request.Item == bad && !DownloadingIptv,
                "failed item does not block the queue");
            failedDownloads.Clear();
            await TestRecording(channels[0]);
            stop.Cancel();
            try { await serve; } catch (OperationCanceledException) { }
            server.Stop();
            prefs = Storage.Load<Preferences>("profile");
            var saved = SavedCopy(episode)!;
            Check(prefs.Offline.Count == 4 && saved.SeriesTitle == "Orbit" && saved.Item.Url == "" &&
                prefs.Offline.Where(file => file.Item.Kind != "recording").All(file => File.ReadAllBytes(VideoPath(file)).SequenceEqual(clip)), "offline library persisted byte-for-byte");
            Navigate("Settings");
            var settingsScroll = Page.Children.OfType<ScrollViewer>().Single();
            settingsScroll.ScrollToBottom();
            Notice.Visibility = Visibility.Collapsed;
            await Capture("RecordingSettings");
            Width = 1200; Height = 790;
            Navigate("Offline");
            Notice.Visibility = Visibility.Collapsed;
            await Capture("OfflineReady");
            PlaySaved(prefs.Offline.First(video => video.Item.Kind == "recording"));
            for (int i = 0; i < 40 && Video.PositionMs < 300; i++) await Task.Delay(130);
            Check(Video.State == PlaybackState.Playing && Video.PositionMs > 0 && Video.AudioTracks.Any(t => t.Id >= 0), "recorded audio and video offline");
            StopPlayback();
            await Video.StopAsync();
            var folder = Directory.CreateDirectory(Path.Combine(Storage.Root, "TV archive")).FullName;
            Check(CheckFolder(folder) == folder && !Directory.EnumerateFileSystemEntries(folder).Any(), "check recording folder without leaving probe files");
            if (Environment.GetEnvironmentVariable("TELLYHO_SMOKE_LOOPBACK_SHARE") == "1")
            {
                folder = @"\\localhost\" + folder[0] + "$" + folder[2..];
                Check(await Task.Run(() => CheckFolder(folder)) == folder, "Windows loopback share is writable");
            }
            var pending = prefs.Offline.Last(video => video.Item.Kind == "recording");
            var move = pending with { PendingFolder = Path.Combine(folder, "unavailable") };
            prefs.Offline[prefs.Offline.IndexOf(pending)] = move;
            await ArchiveRecording(move);
            Check(IsComplete(move) && prefs.Offline.Contains(move), "retain playable local recording if destination is unavailable");
            Directory.CreateDirectory(move.PendingFolder);
            await ArchiveRecording(move);
            prefs = Storage.Load<Preferences>("profile");
            var moved = prefs.Offline.Single(video => video.RecordingFolder != "");
            Check(IsComplete(moved) && !File.Exists(VideoPath(pending)) && moved.PlayId == pending.PlayId, "recording moved with stable playback history");
            PlaySaved(moved);
            for (int i = 0; i < 50 && Video.PositionMs < 300; ++i) await Task.Delay(130);
            Check(Video.State == PlaybackState.Playing && Video.PositionMs > 0 && Video.CanSeek && Video.DurationMs > 0,
                "play from custom recording folder " + Video.State + " duration " + Video.DurationMs);
            StopPlayback();
            await Video.StopAsync();
            PlaySaved(saved);
            for (int i = 0; i < 50 && Video.PositionMs < 300; i++) await Task.Delay(120);
            Check(Video.State == PlaybackState.Playing && Video.PositionMs > 0 && Video.CanSeek && current?.Kind == "file",
                "local playback and seeking after the provider is shut down");
            Video.Seek(8000);
            for (int i = 0; i < 25 && Video.PositionMs < 7000; i++) await Task.Delay(120);
            StopPlayback();
            await Video.StopAsync();
            Check(prefs.History.Any(h => h.Item.Id == saved.PlayId && h.Position >= 7000), "download resume after stopping");
            File.WriteAllBytes(VideoPath(saved), [1]);
            Check(SavedCopy(episode) == null && !IsComplete(saved), "truncated files are not ready");
        }
        catch (Exception e)
        {
            File.WriteAllText(Path.Combine(Storage.Root, "error.txt"), e.ToString());
            Environment.ExitCode = 1;
        }
        finally { Close(); }
    }
}
