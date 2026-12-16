using System.Net.Http;
using System.Xml.Linq;

namespace TellyHo;

public static partial class Providers
{
    private static Task<XElement> PlexPageAsync(ProviderHttp http, Source source, string path, CancellationToken token) =>
        http.ReadAsync(Root(source) + path, async (stream, ct) =>
        {
            using var reader = Xml(stream);
            var page = await XElement.LoadAsync(reader, LoadOptions.None, ct);
            if (page.Name != "MediaContainer")
            {
                throw new ProviderException("The server did not return a Plex library.");
            }
            return page;
        }, token, 16 * 1024 * 1024);

    private static async Task PlexCatalogueAsync(ProviderHttp http, Source source, Library library,
        IProgress<string>? progress, CancellationToken token)
    {
        progress?.Report("Checking Plex libraries…");
        var sections = await PlexPageAsync(http, source, "/library/sections", token);
        foreach (var (section, type, kind) in new[] { ("films", "movie", "film"), ("series", "show", "series") })
        {
            try
            {
                var items = new List<MediaItem>();
                foreach (var directory in sections.Elements("Directory").Where(row => (string?)row.Attribute("type") == type))
                {
                    progress?.Report($"Loading Plex {section}…");
                    string key = NumberKey((string?)directory.Attribute("key") ?? "");
                    string group = Limit((string?)directory.Attribute("title") ?? "Plex");
                    items.AddRange(await PlexItemsAsync(http, source, $"/library/sections/{key}/all", group, kind, "", token));
                }
                (kind == "film" ? library.Films : library.Series).AddRange(items.DistinctBy(item => item.Id));
            }
            catch (ProviderException error)
            {
                Failed(library, section, error);
            }
        }
        // Only an explicit Directory permission changes a saved library's access.
        // MediaContainer flags apply to the entire collection, not individual videos.
        if (library.Films.Count + library.Series.Count == 0) return;
        var denied = source.PlexDeniedDownloadSections.ToHashSet();
        foreach (var directory in sections.Elements("Directory"))
        {
            if ((string?)directory.Attribute("type") is not ("movie" or "show")) continue;
            string key = (string?)directory.Attribute("key") ?? "";
            if (key.Length == 0 || !key.All(char.IsAsciiDigit)) continue;
            switch (((string?)directory.Attribute("allowSync"))?.Trim().ToLowerInvariant())
            {
                case "0" or "false": denied.Add(key); break;
                case "1" or "true": denied.Remove(key); break;
            }
        }
        source.PlexDeniedDownloadSections = denied.ToArray();
    }

    private static async Task<List<MediaItem>> PlexItemsAsync(ProviderHttp http, Source source, string path,
        string group, string kind, string parentId, CancellationToken token)
    {
        var items = new List<MediaItem>();
        int offset = 0;
        int total;
        do
        {
            string query = $"?X-Plex-Container-Start={offset}&X-Plex-Container-Size=200";
            if (kind != "episode") query += "&includeOptionalElements=Rating";
            var page = await PlexPageAsync(http, source, path + query, token);
            var rows = page.Elements().ToList();
            total = Number((string?)page.Attribute("totalSize") ?? "", offset + rows.Count);
            if (total > 200_000 || (rows.Count == 0 && offset < total) || Number((string?)page.Attribute("offset") ?? "", offset) != offset)
            {
                throw new ProviderException("Plex returned an incomplete or oversized library.");
            }
            foreach (var row in rows)
            {
                token.ThrowIfCancellationRequested();
                string Field(string name) => ((string?)row.Attribute(name) ?? "").Trim();
                string rowKind = Field("type") switch { "show" => "series", "movie" => "film", "episode" => "episode", _ => "" };
                if (rowKind != kind)
                {
                    continue;
                }
                string key = NumberKey(Field("ratingKey"));
                var part = row.Elements("Media").Select(media => media.Elements("Part").ToList())
                    .FirstOrDefault(parts => parts.Count == 1)?.Single();
                string url = PlexResource(source, (string?)part?.Attribute("key") ?? "", "/library/parts/");
                if (kind != "series" && url == "")
                {
                    continue;
                }
                items.Add(new MediaItem
                {
                    Id = $"{source.Id}:{kind}:{key}",
                    Key = key,
                    SourceId = source.Id,
                    Kind = kind,
                    ParentId = parentId,
                    Title = Limit(Or(Field("title"), "Untitled")),
                    Description = Limit(Field("summary"), 4096),
                    Group = group,
                    Year = Field("year"),
                    Rating = Or(Field("audienceRating"), Field("rating")),
                    ImdbRating = PlexImdbRating(row),
                    Season = Number(Field("parentIndex")),
                    Episode = Number(Field("index")),
                    Added = Timestamp(Field("addedAt")),
                    Poster = PlexResource(source, Field("thumb"), "/library/metadata/"),
                    Url = url
                });
            }
            offset += rows.Count;
        } while (offset < total);
        return items;
    }

    private static int PlexImdbRating(XElement row)
    {
        const string source = "imdb://image.rating";
        foreach (var rating in row.Elements("Rating"))
        {
            if ((string?)rating.Attribute("image") != source) continue;
            int value = MediaItem.RatingTenths((string?)rating.Attribute("value"));
            if (value != 0) return value;
        }
        if ((string?)row.Attribute("audienceRatingImage") == source)
        {
            int value = MediaItem.RatingTenths((string?)row.Attribute("audienceRating"));
            if (value != 0) return value;
        }
        return (string?)row.Attribute("ratingImage") == source ? MediaItem.RatingTenths((string?)row.Attribute("rating")) : 0;
    }

    // Older caches and some Plex servers only have the full set of ratings on the metadata endpoint.
    // Fetch a page in one request, matching by identity because Plex can omit or reorder results.
    internal static async Task<Dictionary<MediaItem, int>> PlexRatingsAsync(Source source, IEnumerable<MediaItem> items,
        CancellationToken token, HttpClient? client = null)
    {
        var scores = new Dictionary<MediaItem, int>();
        if (source.Kind != "Plex") return scores;
        var wanted = items.Where(item => item.SourceId == source.Id && item.Kind is "film" or "series" &&
                item.Key.Length is > 0 and <= 20 && item.Key.All(char.IsAsciiDigit) &&
                item.ImdbRating == 0 && !item.CheckedPlexRatings)
            .DistinctBy(item => item.Key).Take(BrowsePageSize).ToDictionary(item => item.Key);
        if (wanted.Count == 0) return scores;
        Validate(source);
        var path = "/library/metadata/" + string.Join(",", wanted.Keys) + "?includeOptionalElements=Rating";
        var page = await PlexPageAsync(new ProviderHttp(source, client), source, path, token).ConfigureAwait(false);
        foreach (var row in page.Elements())
        {
            if (!wanted.TryGetValue((string?)row.Attribute("ratingKey") ?? "", out var item) ||
                (string?)row.Attribute("type") != (item.Kind == "film" ? "movie" : "show") ||
                Limit(((string?)row.Attribute("title") ?? "").Trim()) != item.Title) continue;
            scores[item] = PlexImdbRating(row);
        }
        return scores;
    }

    private static string NumberKey(string key) =>
        key.Length > 0 && key.All(char.IsAsciiDigit) ? key : throw new ProviderException("Plex returned an invalid library identifier.");

    private static string PlexResource(Source source, string path, string prefix)
    {
        if (!path.StartsWith(prefix, StringComparison.Ordinal) || path.Contains("..") || path.IndexOfAny(['?', '#', '\\']) >= 0
            || path.Any(char.IsControl))
        {
            return "";
        }
        string resource = Root(source) + path;
        return ProviderHttp.IsWebUrl(resource) ? resource + "?X-Plex-Token=" + Escape(source.Password) : "";
    }
}
