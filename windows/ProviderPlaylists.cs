using System.Globalization;
using System.IO;
using System.Security.Cryptography;
using System.Text;
using System.Text.RegularExpressions;
using System.Xml;

namespace TellyHo;

public static partial class Providers
{
    private static readonly Regex AttributePattern = new(
        """([\w-]+)\s*=\s*(?:"([^"]*)"|'([^']*)'|([^\s,]+))""", RegexOptions.NonBacktracking);

    private static async Task<(List<Channel> Channels, string Guide)> PlaylistAsync(Stream stream, Source source, CancellationToken token)
    {
        using var reader = new StreamReader(stream, Encoding.UTF8, true, 65536, leaveOpen: true);
        var channels = new List<Channel>();
        var seen = new HashSet<string>();
        var address = new Uri(source.Url);
        bool header = false;
        string guide = "";
        Channel? pending = null;
        while (await reader.ReadLineAsync(token) is { } raw)
        {
            token.ThrowIfCancellationRequested();
            string line = raw.Trim();
            if (line == "")
            {
                continue;
            }
            if (!header)
            {
                if (!line.StartsWith("#EXTM3U", StringComparison.OrdinalIgnoreCase))
                {
                    throw new ProviderException("The address did not return an extended M3U playlist.");
                }
                header = true;
                var attributes = Attributes(line);
                string link = Or(attributes.GetValueOrDefault("url-tvg", ""), attributes.GetValueOrDefault("x-tvg-url", ""));
                guide = Resolve(address, link.Split(',')[0].Trim());
            }
            else if (line.StartsWith("#EXTINF:", StringComparison.OrdinalIgnoreCase))
            {
                int comma = TitleStart(line);
                var attributes = Attributes(comma == -1 ? line : line[..comma]);
                string Attr(string key) => attributes.GetValueOrDefault(key, "");
                string name = comma == -1 ? "" : line[(comma + 1)..].Trim();
                pending = new Channel
                {
                    SourceId = source.Id,
                    Name = Limit(Or(name, Or(Attr("tvg-name"), "Unnamed channel"))),
                    Group = Limit(Attr("group-title")),
                    EpgId = Limit(Attr("tvg-id")),
                    Logo = Resolve(address, Attr("tvg-logo")),
                    CatchupDays = Math.Min(30, Number(Attr("catchup-days"))),
                    CatchupTemplate = Attr("catchup-source")
                };
            }
            else if (pending != null && line.StartsWith("#EXTGRP:", StringComparison.OrdinalIgnoreCase))
            {
                pending.Group = Limit(line[8..].Trim());
            }
            else if (pending != null && !line.StartsWith('#'))
            {
                string url = Resolve(address, line);
                if (url != "" && seen.Add(url))
                {
                    pending.Url = url;
                    pending.Key = Convert.ToHexString(SHA256.HashData(Encoding.UTF8.GetBytes(url)));
                    pending.Id = $"{source.Id}:live:{pending.Key}";
                    pending.Group = Or(pending.Group, "Uncategorised");
                    if (pending.CatchupTemplate.StartsWith('?') || pending.CatchupTemplate.StartsWith('&'))
                    {
                        pending.CatchupTemplate = url + pending.CatchupTemplate;
                    }
                    if (!ProviderHttp.IsWebUrl(pending.CatchupTemplate))
                    {
                        pending.CatchupDays = 0;
                        pending.CatchupTemplate = "";
                    }
                    channels.Add(pending);
                }
                pending = null;
            }
        }
        if (pending != null)
        {
            throw new ProviderException("The last playlist entry was incomplete. Refresh again later.");
        }
        return (channels, guide);
    }

    private static string Resolve(Uri address, string value) =>
        value != "" && Uri.TryCreate(address, value, out var uri) && ProviderHttp.IsWebUrl(uri.AbsoluteUri)
            ? uri.AbsoluteUri : "";

    private static Dictionary<string, string> Attributes(string line)
    {
        var result = new Dictionary<string, string>(StringComparer.OrdinalIgnoreCase);
        foreach (Match match in AttributePattern.Matches(line))
        {
            result[match.Groups[1].Value] = (match.Groups[2].Value + match.Groups[3].Value + match.Groups[4].Value).Trim();
        }
        return result;
    }

    private static int TitleStart(string line)
    {
        char quote = '\0';
        for (int i = 0; i < line.Length; i++)
        {
            if (line[i] is '"' or '\'')
            {
                if (quote == '\0')
                {
                    quote = line[i];
                }
                else if (quote == line[i])
                {
                    quote = '\0';
                }
            }
            else if (line[i] == ',' && quote == '\0')
            {
                return i;
            }
        }
        return -1;
    }

    private static string? PlaylistCatchup(string template, Programme show, DateTimeOffset now)
    {
        string start = show.Start.ToUnixTimeSeconds().ToString(CultureInfo.InvariantCulture);
        string end = show.End.ToUnixTimeSeconds().ToString(CultureInfo.InvariantCulture);
        string duration = ((long)(show.End - show.Start).TotalSeconds).ToString(CultureInfo.InvariantCulture);
        string url = template.Replace("${", "{")
            .Replace("{utc}", start).Replace("{start}", start)
            .Replace("{utcend}", end).Replace("{end}", end)
            .Replace("{duration}", duration).Replace("{lutc}", now.ToUnixTimeSeconds().ToString(CultureInfo.InvariantCulture));
        return !url.Contains('{') && ProviderHttp.IsWebUrl(url) ? url : null;
    }

    private static XmlReader Xml(Stream stream) => XmlReader.Create(stream, new XmlReaderSettings
    {
        Async = true,
        XmlResolver = null,
        DtdProcessing = DtdProcessing.Ignore,
        IgnoreComments = true,
        IgnoreWhitespace = true,
        MaxCharactersInDocument = 512L * 1024 * 1024
    });

    private static readonly string[] GuideFormats = ["yyyyMMddHHmmss zzz", "yyyyMMddHHmm zzz", "yyyyMMddHHmmss", "yyyyMMddHHmm"];

    private static bool GuideTime(string? value, out DateTimeOffset time)
    {
        string text = value?.Trim() ?? "";
        if (text.Length > 5 && text[^5] is '+' or '-')
        {
            text = text.Insert(text.Length - 2, ":");
        }
        return DateTimeOffset.TryParseExact(text, GuideFormats, CultureInfo.InvariantCulture,
            DateTimeStyles.AllowWhiteSpaces | DateTimeStyles.AssumeUniversal | DateTimeStyles.AdjustToUniversal, out time);
    }

    private static async Task GuideAsync(ProviderHttp http, string guideUrl, List<Channel> channels, CancellationToken token)
    {
        var ids = channels.Where(channel => channel.EpgId != "").Select(channel => channel.EpgId).ToHashSet(StringComparer.OrdinalIgnoreCase);
        var earliest = DateTimeOffset.UtcNow.AddDays(-Math.Clamp(channels.Max(channel => channel.CatchupDays), 2, 30));
        var guide = await http.ReadAsync(guideUrl, async (stream, ct) =>
        {
            using var reader = Xml(stream);
            if (await reader.MoveToContentAsync() != XmlNodeType.Element || reader.LocalName != "tv")
            {
                throw new ProviderException("The provider did not return an XMLTV guide.");
            }
            var schedules = new Dictionary<string, List<Programme>>(StringComparer.OrdinalIgnoreCase);
            int count = 0;
            while (await reader.ReadAsync())
            {
                ct.ThrowIfCancellationRequested();
                if (reader.NodeType != XmlNodeType.Element || reader.Depth != 1 || reader.LocalName != "programme")
                {
                    continue;
                }
                string id = reader.GetAttribute("channel")?.Trim() ?? "";
                if (!ids.Contains(id) || !GuideTime(reader.GetAttribute("start"), out var start)
                    || !GuideTime(reader.GetAttribute("stop"), out var end) || end <= start || end < earliest)
                {
                    continue;
                }
                if (++count > 1_000_000)
                {
                    throw new ProviderException("The guide exceeds one million listings.");
                }
                var show = new Programme { Start = start, End = end };
                if (!reader.IsEmptyElement)
                {
                    await ReadProgrammeAsync(reader, show);
                }
                show.Title = Or(show.Title, "Programme information unavailable");
                if (!schedules.TryGetValue(id, out var list))
                {
                    schedules.Add(id, list = []);
                }
                list.Add(show);
            }
            if (count == 0)
            {
                throw new ProviderException("No guide listings matched these channels.");
            }
            return schedules;
        }, token);

        foreach (var list in guide.Values)
        {
            token.ThrowIfCancellationRequested();
            list.Sort((a, b) => a.Start.CompareTo(b.Start));
        }
        foreach (var channel in channels)
        {
            if (guide.TryGetValue(channel.EpgId, out var shows))
            {
                channel.Shows = shows;
            }
        }
    }

    private static async Task ReadProgrammeAsync(XmlReader reader, Programme show)
    {
        string field = "";
        while (await reader.ReadAsync() && reader.Depth > 1)
        {
            if (reader.Depth == 2 && reader.NodeType == XmlNodeType.Element)
            {
                field = reader.LocalName;
                if (field == "icon" && show.Poster == "")
                {
                    show.Poster = ImageUrl(reader.GetAttribute("src") ?? "");
                }
            }
            else if (reader.Depth == 3 && reader.NodeType is XmlNodeType.Text or XmlNodeType.CDATA)
            {
                if (field == "title" && show.Title == "")
                {
                    show.Title = Limit((await reader.GetValueAsync()).Trim());
                }
                else if (field == "desc" && show.Description == "")
                {
                    show.Description = Limit((await reader.GetValueAsync()).Trim(), 4096);
                }
            }
        }
    }
}
