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
