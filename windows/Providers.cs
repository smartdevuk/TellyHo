using System.Globalization;
using System.IO;
using System.Net.Http;
using System.Text.Json;

namespace TellyHo;

public static partial class Providers
{
    internal const int BrowsePageSize = 36;

    public static Task<Library> ImportAsync(Source source, IProgress<string>? progress, CancellationToken token) =>
        Task.Run(() => ImportAsync(source, progress, token, null), token);

    internal static async Task<Library> ImportAsync(Source source, IProgress<string>? progress,
        CancellationToken token, HttpClient? client)
    {
        token.ThrowIfCancellationRequested();
        Validate(source);
        var http = new ProviderHttp(source, client);
        var library = new Library();
        string guideUrl = source.GuideUrl.Trim();
        switch (source.Kind)
        {
            case "Xtream":
                progress?.Report("Checking your Xtream account…");
                using (var account = await JsonAsync(http, Endpoint(source), token))
                {
                    var user = Property(account.RootElement, "user_info");
                    if (Text(user, "auth") != "1")
                    {
                        throw new ProviderException("The provider rejected these Xtream credentials.");
                    }
                    if (Text(user, "status").ToLowerInvariant() is "expired" or "disabled" or "banned")
                    {
                        throw new ProviderException("The provider reports that this account is no longer active.");
                    }
                    source.TimeZone = Zone(Text(Property(account.RootElement, "server_info"), "timezone")).Id;
                }
                await XtreamCatalogueAsync(http, source, library, progress, token);
                if (guideUrl == "")
                {
                    guideUrl = $"{Root(source)}/xmltv.php?{Credentials(source)}";
                }
                break;
            case "M3U":
                progress?.Report("Reading the playlist…");
                var playlist = await http.ReadAsync(source.Url, (stream, ct) => PlaylistAsync(stream, source, ct), token);
                library = playlist.Library;
                if (guideUrl == "")
                {
                    guideUrl = playlist.Guide;
                }
                break;
            case "Plex":
                await PlexCatalogueAsync(http, source, library, progress, token);
                break;
        }

        if (library.Channels.Count + library.Films.Count + library.Series.Count == 0)
        {
            throw new ProviderException(library.Warnings.FirstOrDefault() ?? "The provider returned no channels, films or series.");
        }
        if (guideUrl != "" && library.Channels.Any(channel => channel.EpgId != ""))
        {
            progress?.Report("Loading the TV guide…");
            try
            {
                await GuideAsync(http, guideUrl, library.Channels, token);
            }
            catch (ProviderException error)
            {
                Failed(library, "guide", error);
            }
        }
        token.ThrowIfCancellationRequested();
        return library;
    }

    public static Task<List<MediaItem>> EpisodesAsync(Source source, MediaItem series, CancellationToken token) =>
        Task.Run(() => EpisodesAsync(source, series, token, null), token);

    internal static async Task<List<MediaItem>> EpisodesAsync(Source source, MediaItem series,
        CancellationToken token, HttpClient? client)
    {
        token.ThrowIfCancellationRequested();
        Validate(source);
        if (series.SourceId != source.Id || series.Kind != "series" || series.Key == "")
        {
            throw new ProviderException("This series is unavailable from this source.");
        }
        if (source.Kind == "M3U")
        {
            if (series.PlaylistEpisodes is not { Count: > 0 } items)
            {
                throw new ProviderException("Refresh this playlist to load its episodes.");
            }
            return items.Where(item => item.SourceId == source.Id && item.ParentId == series.Id && item.Kind == "episode")
                .OrderBy(item => item.Season).ThenBy(item => item.Episode).ToList();
        }
        var http = new ProviderHttp(source, client);
        var episodes = source.Kind == "Plex"
            ? await PlexItemsAsync(http, source, $"/library/metadata/{NumberKey(series.Key)}/allLeaves",
                series.Group, "episode", series.Id, token)
            : await XtreamEpisodesAsync(http, source, series, token);
        token.ThrowIfCancellationRequested();
        return episodes.DistinctBy(item => item.Id).OrderBy(item => item.Season).ThenBy(item => item.Episode).ToList();
    }

    public static string? CatchupUrl(Source source, Channel channel, Programme show)
    {
        var now = DateTimeOffset.UtcNow;
        if (channel.SourceId != source.Id || channel.CatchupDays <= 0 || show.Start >= now || show.End <= show.Start
            || show.Start < now.AddDays(-Math.Min(channel.CatchupDays, 30)) || !channel.Shows.Contains(show))
        {
            return null;
        }
        if (source.Kind == "M3U")
        {
            return PlaylistCatchup(channel.CatchupTemplate, show, now);
        }
        if (source.Kind != "Xtream" || channel.Key == "")
        {
            return null;
        }
        var start = DateTimeOffset.FromUnixTimeSeconds(show.Start.ToUnixTimeSeconds() / 60 * 60);
        string stamp = TimeZoneInfo.ConvertTime(start, Zone(source.TimeZone)).ToString("yyyy-MM-dd':'HH-mm", CultureInfo.InvariantCulture);
        int minutes = (int)Math.Ceiling((show.End - start).TotalMinutes);
        return $"{Root(source)}/timeshift/{AccountPath(source)}/{minutes}/{stamp}/{Escape(channel.Key)}.ts";
    }

    private static void Validate(Source source)
    {
        if (source.Kind is not ("Xtream" or "Plex" or "M3U") || !ProviderHttp.IsWebUrl(source.Url))
        {
            throw new ProviderException("Enter a valid HTTP or HTTPS provider address.");
        }
        var uri = new Uri(source.Url);
        if (source.Kind != "M3U" && (uri.Query != "" || uri.Fragment != ""))
        {
            throw new ProviderException("Enter the server address without query parameters or a fragment.");
        }
        if (source.Kind == "Xtream" && (string.IsNullOrWhiteSpace(source.Username) || source.Password == ""))
        {
            throw new ProviderException("Enter your Xtream username and password.");
        }
        if (source.Kind == "Plex" && (string.IsNullOrWhiteSpace(source.Password) || source.Password.Any(char.IsControl)))
        {
            throw new ProviderException("Enter a valid Plex access token.");
        }
    }

    private static TimeZoneInfo Zone(string name) =>
        TimeZoneInfo.TryFindSystemTimeZoneById(name, out var zone) ? zone : TimeZoneInfo.Utc;

    private static void Failed(Library library, string section, ProviderException error)
    {
        library.FailedSections.Add(section);
        library.Warnings.Add($"Could not refresh {section}. {error.Message}");
    }

    private static string Root(Source source) => source.Url.Trim().TrimEnd('/');
    private static string Escape(string value) => Uri.EscapeDataString(value);
    private static string Credentials(Source source) => $"username={Escape(source.Username)}&password={Escape(source.Password)}";
    private static string AccountPath(Source source) => $"{Escape(source.Username)}/{Escape(source.Password)}";
    private static string Endpoint(Source source, string action = "") =>
        $"{Root(source)}/player_api.php?{Credentials(source)}" + (action == "" ? "" : $"&action={action}");
    private static string StreamUrl(Source source, string kind, string key, string extension) =>
        $"{Root(source)}/{kind}/{AccountPath(source)}/{Escape(key)}.{extension}";

    private static string Extension(JsonElement item)
    {
        string extension = Text(item, "container_extension");
        return extension.Length is >= 1 and <= 8 && extension.All(char.IsAsciiLetterOrDigit) ? extension : "mp4";
    }

    private static string Limit(string value, int length = 255) => value.Length > length ? value[..length] : value;
    private static string Or(string value, string fallback) => value == "" ? fallback : value;
    private static string ImageUrl(string value) => ProviderHttp.IsWebUrl(value) ? value : "";
    private static int Number(string value, int fallback = 0) =>
        int.TryParse(value, NumberStyles.None, CultureInfo.InvariantCulture, out var number) ? number : fallback;
    private static long Timestamp(string value) =>
        long.TryParse(value, NumberStyles.None, CultureInfo.InvariantCulture, out var number) && number <= 253402300799 ? number : 0;
    private static JsonElement Property(JsonElement item, string key) =>
        item.ValueKind == JsonValueKind.Object && item.TryGetProperty(key, out var value) ? value : default;

    private static string Text(JsonElement item, string key, int length = 255)
    {
        var property = Property(item, key);
        string text = property.ValueKind switch
        {
            JsonValueKind.String => property.GetString()?.Trim() ?? "",
            JsonValueKind.Number => property.GetRawText(),
            JsonValueKind.True => "1",
            _ => ""
        };
        return text == "null" ? "" : Limit(text, length);
    }

    private static Task<JsonDocument> JsonAsync(ProviderHttp http, string url, CancellationToken token) =>
        http.ReadAsync(url, (stream, ct) => JsonDocument.ParseAsync(stream, cancellationToken: ct), token, 16 * 1024 * 1024);

    private static int XtreamImdbRating(JsonElement row)
    {
        ReadOnlySpan<string> names = ["imdb_rating", "imdbRating", "imdb_score", "imdbScore"];
        foreach (string name in names)
        {
            var value = Property(row, name);
            if (value.ValueKind is not (JsonValueKind.Number or JsonValueKind.String)) continue;
            int score = MediaItem.RatingTenths(value.ToString());
            if (score != 0) return score;
        }
        return 0;
    }

    private static async Task XtreamCatalogueAsync(ProviderHttp http, Source source, Library library,
        IProgress<string>? progress, CancellationToken token)
    {
        foreach (var (section, type, action) in new[]
        {
            ("channels", "live", "get_live_streams"), ("films", "vod", "get_vod_streams"), ("series", "series", "get_series")
        })
        {
            progress?.Report($"Loading {section}…");
            var groups = new Dictionary<string, string>();
            try
            {
                using var categories = await JsonAsync(http, Endpoint(source, $"get_{type}_categories"), token);
                if (categories.RootElement.ValueKind == JsonValueKind.Array)
                {
                    foreach (var row in categories.RootElement.EnumerateArray())
                    {
                        groups[Text(row, "category_id")] = Text(row, "category_name");
                    }
                }
            }
            catch (ProviderException)
            {
                library.Warnings.Add($"The provider did not supply categories for {section}.");
            }

            try
            {
                var page = await http.ReadAsync(Endpoint(source, action),
                    (stream, ct) => XtreamRowsAsync(stream, source, type, groups, ct), token);
                library.Channels.AddRange(page.Channels);
                library.Films.AddRange(page.Films);
                library.Series.AddRange(page.Series);
            }
            catch (ProviderException error)
            {
                Failed(library, section, error);
            }
        }
    }

    private static async Task<Library> XtreamRowsAsync(Stream stream, Source source, string type,
        Dictionary<string, string> groups, CancellationToken token)
    {
        var page = new Library();
        var seen = new HashSet<string>();
        await foreach (var row in JsonSerializer.DeserializeAsyncEnumerable<JsonElement>(stream, cancellationToken: token))
        {
            token.ThrowIfCancellationRequested();
            string key = Text(row, type == "series" ? "series_id" : "stream_id");
            if (key == "" || !seen.Add(key))
            {
                continue;
            }
            string name = Or(Text(row, "name"), "Untitled");
            string group = Or(groups.GetValueOrDefault(Text(row, "category_id"), ""), "Uncategorised");
            string logo = ImageUrl(Or(Text(row, "stream_icon", 4096), Text(row, "cover", 4096)));
            if (type == "live")
            {
                page.Channels.Add(new Channel
                {
                    Id = $"{source.Id}:live:{key}",
                    Key = key,
                    SourceId = source.Id,
                    Name = name,
                    Group = group,
                    Logo = logo,
                    EpgId = Text(row, "epg_channel_id"),
                    Url = StreamUrl(source, "live", key, "m3u8"),
                    CatchupDays = Text(row, "tv_archive") == "1" ? Math.Min(30, Number(Text(row, "tv_archive_duration"))) : 0
                });
            }
            else
            {
                bool film = type == "vod";
                string kind = film ? "film" : "series";
                (film ? page.Films : page.Series).Add(new MediaItem
                {
                    Id = $"{source.Id}:{kind}:{key}",
                    SourceId = source.Id,
                    Key = key,
                    Kind = kind,
                    Title = name,
                    Poster = logo,
                    Group = group,
                    Year = Text(row, "year"),
                    Rating = Text(row, "rating"),
                    ImdbRating = XtreamImdbRating(row),
                    Description = Text(row, "plot", 4096),
                    Added = Timestamp(Or(Text(row, "added"), Text(row, "last_modified"))),
                    Url = film ? StreamUrl(source, "movie", key, Extension(row)) : ""
                });
            }
        }
        return page;
    }

    private static async Task<List<MediaItem>> XtreamEpisodesAsync(ProviderHttp http, Source source,
        MediaItem series, CancellationToken token)
    {
        string url = Endpoint(source, "get_series_info") + "&series_id=" + Escape(series.Key);
        using var doc = await JsonAsync(http, url, token);
        var seasons = Property(doc.RootElement, "episodes");
        var result = new List<MediaItem>();
        if (seasons.ValueKind == JsonValueKind.Object)
        {
            foreach (var season in seasons.EnumerateObject())
            {
                AddSeason(season.Value, Number(season.Name));
            }
        }
        else if (seasons.ValueKind == JsonValueKind.Array)
        {
            AddSeason(seasons, 1);
        }
        else
        {
            throw new ProviderException("The provider did not return episode details.");
        }
        return result;

        void AddSeason(JsonElement rows, int season)
        {
            if (rows.ValueKind != JsonValueKind.Array)
            {
                return;
            }
            int index = 0;
            foreach (var row in rows.EnumerateArray())
            {
                token.ThrowIfCancellationRequested();
                index++;
                if (row.ValueKind == JsonValueKind.Array)
                {
                    AddSeason(row, index);
                    continue;
                }
                string key = Text(row, "id");
                if (key == "")
                {
                    continue;
                }
                var info = Property(row, "info");
                int episode = Number(Text(row, "episode_num"), index);
                result.Add(new MediaItem
                {
                    Id = $"{source.Id}:episode:{key}",
                    Key = key,
                    SourceId = source.Id,
                    Kind = "episode",
                    ParentId = series.Id,
                    Group = series.Group,
                    Season = Number(Text(row, "season"), season),
                    Episode = episode,
                    Title = Or(Text(row, "title"), $"Episode {episode}"),
                    Description = Text(info, "plot", 4096),
                    Poster = Or(ImageUrl(Text(info, "movie_image", 4096)), series.Poster),
                    Rating = Text(info, "rating"),
                    Added = Timestamp(Text(row, "added")),
                    Url = StreamUrl(source, "series", key, Extension(row))
                });
            }
        }
    }
}
