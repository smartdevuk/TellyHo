using System.Net;
using System.Net.Http;
using System.Text.Json;

namespace TellyHo;

public static class PlexOfflineTests
{
    public static void Run()
    {
        OriginalFilmAsync().GetAwaiter().GetResult();
        EpisodeAsync().GetAwaiter().GetResult();
        SharedFilmAsync().GetAwaiter().GetResult();
        RefusalsAsync().GetAwaiter().GetResult();
    }

    private static void Check(bool condition, string message)
    {
        if (!condition) throw new InvalidOperationException(message);
    }

    private sealed class PlexHost : HttpMessageHandler
    {
        private const string FilePath = "/library/parts/91/17202003/file.mkv";
        public Source Source { get; } = new()
        {
            Id = "device", Kind = "Plex", Url = "https://old.plex.direct:32400", Password = "secret-old",
            PlexProfileId = "12", PlexServerId = "machine", PlexAccountToken = "secret-profile"
        };
        public MediaItem Item { get; } = new()
        {
            Id = "device:film:42", Kind = "film", SourceId = "device", Key = "42", Title = "Moon",
            Url = "https://old.plex.direct:32400" + FilePath + "?X-Plex-Token=secret-old"
        };
        public object Account { get; init; } = new { id = 12, subscription = new { active = true, plan = "lifetime" } };
        public bool Shared { get; init; }
        public object? LibraryPermission { get; init; }
        public object? TitlePermission { get; init; } = "1";
        public object? ServerPermission { get; init; } = 1;
        public object? HomeSubscription { get; init; } = 1;
        public int HomeAdminId { get; init; } = 1;
        public string Machine { get; init; } = "machine";
        public int? Section { get; init; }
        public string PartKey { get; init; } = FilePath;
        public object? PartPermission { get; init; }
        public int PartId { get; init; } = 91;
        public HttpStatusCode Status { get; init; } = HttpStatusCode.OK;
        public int FileSize { get; init; } = 2048;
        public int Requests { get; private set; }
        public int FileRequests { get; private set; }

        protected override Task<HttpResponseMessage> SendAsync(HttpRequestMessage request, CancellationToken token)
        {
            Requests++;
            var uri = request.RequestUri!;
            Check(uri.Scheme == "https" && !uri.AbsoluteUri.Contains("secret")
                && request.Headers.GetValues("X-Plex-Client-Identifier").Single() == Source.Id,
                "A Plex download leaked credentials or changed device identity.");
            string access = request.Headers.TryGetValues("X-Plex-Token", out var values) ? values.Single() : "";
            string profileToken = Source.PlexAccountToken == "" ? Source.Password : Source.PlexAccountToken;
            bool episode = Item.Kind == "episode";
            static Task<HttpResponseMessage> Json(object row) => Task.FromResult(new HttpResponseMessage(HttpStatusCode.OK)
                { Content = new StringContent(JsonSerializer.Serialize(row)) });
            static Task<HttpResponseMessage> Container(object row) => Json(new { MediaContainer = row });

            switch (uri.Host, uri.PathAndQuery, access)
            {
                case ("plex.tv", "/api/v2/user?includeSubscriptions=1", _) when access == profileToken:
                    return Json(Account);
                case ("clients.plex.tv", "/api/v2/resources?includeHttps=1&includeRelay=1&includeIPv6=1", _) when access == profileToken:
                    return Json(new[] { new
                    {
                        provides = "server", clientIdentifier = "machine", owned = !Shared, ownerId = Shared ? 1 : 12,
                        accessToken = "secret-fresh", connections = new[] { new { uri = "https://fresh.plex.direct:32400" } }
                    } });
                case ("clients.plex.tv", "/api/v2/home/users", _) when access == profileToken:
                    return Json(new
                    {
                        subscription = HomeSubscription,
                        users = new[] { new { id = HomeAdminId, admin = true, restricted = false },
                            new { id = 12, admin = false, restricted = true } }
                    });
                case ("fresh.plex.direct", "/identity", ""):
                    return Container(new { machineIdentifier = Machine });
                case ("fresh.plex.direct", "/media/providers", "secret-fresh"):
                    return Container(new { machineIdentifier = "machine", myPlexSubscription = "1", allowSync = ServerPermission });
                case ("fresh.plex.direct", "/library/metadata/42", "secret-fresh"):
                    var part = new { id = PartId, key = PartKey, size = "2048", accessible = "true", exists = 1, allowSync = PartPermission };
                    return Container(new
                    {
                        allowSync = false, librarySectionID = 9, Metadata = new[] { new
                        {
                            ratingKey = "42", title = "Moon", type = episode ? "episode" : "movie",
                            librarySectionID = Section, allowSync = TitlePermission,
                            Media = new[] { new { Part = new[] { part } } }
                        } }
                    });
                case ("fresh.plex.direct", "/library/sections", "secret-fresh"):
                    return Container(new { Directory = new[] { new { key = "9", type = episode ? "show" : "movie", allowSync = LibraryPermission } } });
                case ("fresh.plex.direct", FilePath + "?download=1", "secret-fresh"):
                    FileRequests++;
                    byte[] video = new byte[FileSize];
                    new byte[] { 0x1a, 0x45, 0xdf, 0xa3 }.CopyTo(video, 0);
                    var response = new HttpResponseMessage(Status) { Content = new ByteArrayContent(video) };
                    if (Status == HttpStatusCode.Redirect) response.Headers.Location = new Uri("https://wrong.example/");
                    return Task.FromResult(response);
                default:
                    throw new InvalidOperationException("Unexpected request, unverified server, playback fallback or wrong Plex token.");
            }
        }
    }

    private static async Task OriginalFilmAsync()
    {
        var plex = new PlexHost { Account = new { id = 12 }, TitlePermission = null };
        plex.Source.PlexAccountToken = "";
        using var client = new HttpClient(plex);
        var folder = Directory.CreateTempSubdirectory("tellyho-plex-");
        try
        {
            var saved = await OfflineTransfer.SaveAsync(plex.Source, plex.Item, new Progress<double>(), default, client, folder.FullName);
            Check(plex.FileRequests == 1 && saved.FileName.EndsWith(".mkv")
                && saved.Bytes == 2048 && saved.PlexSectionId == "9" && saved.AccessibleTo(plex.Source) && saved.Matches(plex.Source, plex.Item)
                && new FileInfo(Path.Combine(folder.FullName, saved.FileName)).Length == 2048
                && !JsonSerializer.Serialize(saved).Contains("secret"),
                "A previously linked owner could not save a verified, credential-free Plex video.");
            var otherProfile = plex.Source.Copy();
            otherProfile.PlexProfileId = "13";
            var otherServer = plex.Source.Copy();
            otherServer.PlexServerId = "different-machine";
            Check(!saved.AccessibleTo(null) && !saved.AccessibleTo(otherProfile) && !saved.AccessibleTo(otherServer)
                && !saved.Matches(otherProfile, plex.Item) && !saved.Matches(otherServer, plex.Item)
                && !saved.Matches(plex.Source, new MediaItem { Key = "43", Kind = "film" }),
                "A saved Plex title was incorrectly shared with another profile, server or title.");
        }
        finally { folder.Delete(true); }
    }

    private static async Task EpisodeAsync()
    {
        var plex = new PlexHost { Account = new { id = "12", restricted = "true", subscriptionActive = 0 }, Shared = true };
        plex.Item.Kind = "episode";
        plex.Item.Id = "device:episode:42";
        using var client = new HttpClient(plex);
        var download = await PlexOffline.OpenAsync(plex.Source, plex.Item, client, default);
        using var response = download.Response;
        Check(plex.FileRequests == 1 && download.SectionId == "9" && response.Content.Headers.ContentLength == 2048,
            "An authorised managed profile could not download an episode.");
    }

    private static async Task SharedFilmAsync()
    {
        var plex = new PlexHost
        {
            Account = new { id = 12, subscription = new { active = "1", features = new[] { new { id = "downloads" } } } },
            Shared = true, LibraryPermission = "1"
        };
        using var client = new HttpClient(plex);
        using var response = (await PlexOffline.OpenAsync(plex.Source, plex.Item, client, default)).Response;
        Check(plex.FileRequests == 1, "A Plex Pass viewer with explicit library permission could not save a film.");
    }

    private static async Task RefusalsAsync()
    {
        static async Task Reject(PlexHost plex, string reason, int fileRequests = 0)
        {
            using var client = new HttpClient(plex);
            try
            {
                using var response = (await PlexOffline.OpenAsync(plex.Source, plex.Item, client, default)).Response;
                throw new InvalidOperationException("Plex accepted an invalid download.");
            }
            catch (ProviderException error)
            {
                Check(error.Message.Contains(reason, StringComparison.OrdinalIgnoreCase) && !error.ToString().Contains("secret")
                    && plex.FileRequests == fileRequests, "Unexpected Plex failure, credential leak or unsafe fallback.");
            }
        }

        var manual = new PlexHost();
        manual.Source.PlexProfileId = "";
        await Reject(manual, "sign in");
        Check(manual.Requests == 0, "A manual credential was sent to Plex.");
        await Reject(new PlexHost { Account = new { id = 13 } }, "sign in");
        await Reject(new PlexHost { Machine = "other" }, "verify");
        await Reject(new PlexHost { Account = new { id = 12, subscriptionActive = false } }, "Pass");
        await Reject(new PlexHost { Account = new { id = 12, subscription = new { active = 1, plan = "remote-watch" } } }, "Pass");
        await Reject(new PlexHost { Shared = true, Account = new { id = 12 } }, "Pass");
        await Reject(new PlexHost { Shared = true, Account = new { id = 12, restricted = true }, HomeAdminId = 3 }, "Home");
        await Reject(new PlexHost { Shared = true, Account = new { id = 12, restricted = 1 }, HomeSubscription = 0 }, "Pass");
        await Reject(new PlexHost { LibraryPermission = "0", Shared = true }, "Allow Downloads");
        await Reject(new PlexHost { ServerPermission = false, Shared = true }, "Allow Downloads");
        await Reject(new PlexHost { TitlePermission = null, Shared = true }, "Allow Downloads");
        await Reject(new PlexHost { LibraryPermission = 0 }, "library");
        var revoked = new PlexHost();
        revoked.Source.PlexDeniedDownloadSections = ["9"];
        await Reject(revoked, "Refresh Plex");
        await Reject(new PlexHost { TitlePermission = false }, "title");
        await Reject(new PlexHost { Section = 13 }, "changed");
        await Reject(new PlexHost { PartKey = "https://wrong.example/file.mkv" }, "single file");
        await Reject(new PlexHost { PartId = 92 }, "single file");
        await Reject(new PlexHost { PartPermission = "0" }, "single file");
        await Reject(new PlexHost { Status = HttpStatusCode.Forbidden, Shared = true }, "Allow Downloads", 1);
        await Reject(new PlexHost { Status = HttpStatusCode.Forbidden }, "refused", 1);
        await Reject(new PlexHost { Status = HttpStatusCode.Redirect }, "original", 1);
        await Reject(new PlexHost { FileSize = 1024 }, "complete", 1);
    }
}
