using System.Text.RegularExpressions;

namespace TellyHo;

public sealed record Favourite(string Id, string Source, string Guide, string Name, string Group)
{
    public static Favourite From(Channel c) => new(c.Id, c.SourceId, c.EpgId, c.Name, c.Group);
}
public sealed record Reminder(string ChannelId, string Title, DateTimeOffset Start);
public sealed record Resume(MediaItem Item, long Position, long Duration, DateTimeOffset When);
public sealed record SavedVideo(MediaItem Item, string FileName, DateTimeOffset When);
public sealed class Preferences
{
    public List<Source> Sources { get; set; } = [];
    public List<Favourite> Favourites { get; set; } = [];
    public List<string> Recent { get; set; } = [];
    public List<string> Pinned { get; set; } = [];
    public List<string> GroupOrder { get; set; } = [];
    public bool CompactPinned { get; set; } = true;
    public double CompactWidth { get; set; }
    public double CompactHeight { get; set; }
    public double CompactLeft { get; set; }
    public double CompactTop { get; set; }
    public List<Reminder> Reminders { get; set; } = [];
    public List<Resume> History { get; set; } = [];
    public List<SavedVideo> Offline { get; set; } = [];
    public string Group { get; set; } = "";
    public bool ReplayOnly { get; set; }
    public bool AutoRefresh { get; set; } = true;
    public bool AutoPlay { get; set; }
    public int Volume { get; set; } = 75;
    public int GuideZoom { get; set; } = 100;
}

public static class LibraryState
{
    private static readonly Regex Qualities = new(@"\b(4K|UHD|FHD|FULL HD|HD|SD|720P?|1080[PI]?|2160P?|H\.?26[45]|HEVC|50FPS|BACKUP|RAW)\b|[^\p{L}\p{N}+]", RegexOptions.Compiled | RegexOptions.CultureInvariant);
    // Keep the provider's original order for new groups. Pins have their own independent order.
    public static List<string> OrderedGroupNames(IEnumerable<string> available, Preferences prefs)
    {
        var names = available.Distinct().ToList();
        var remaining = names.ToHashSet();
        return prefs.Pinned.Concat(prefs.GroupOrder).Concat(names).Where(remaining.Remove).ToList();
    }

    public static bool MoveGroup(Preferences prefs, IEnumerable<string> allNames, IList<string> displayed,
        string moving, int gap)
    {
        int index = displayed.IndexOf(moving);
        if (index < 0 || gap < 0 || gap > displayed.Count) return false;
        bool pinned = prefs.Pinned.Contains(moving);
        var sameSection = displayed.Where(s => prefs.Pinned.Contains(s) == pinned).ToList();
        int position = displayed.Take(gap).Count(s => prefs.Pinned.Contains(s) == pinned);
        int from = sameSection.IndexOf(moving);
        if (from < position) position--;
        if (position == from) return false;

        // In a filtered list shuffle only the matching slots. Hidden groups stay in place.
        var slots = sameSection.ToHashSet();
        sameSection.RemoveAt(from);
        sameSection.Insert(position, moving);
        var saved = pinned ? prefs.Pinned : prefs.GroupOrder;
        if (!pinned)
        {
            var known = saved.ToHashSet();
            saved.AddRange(allNames.Where(known.Add));
        }
        int next = 0;
        for (int i = 0; i < saved.Count; i++)
            if (slots.Remove(saved[i])) saved[i] = sameSection[next++];
        return true;
    }

    public static string Station(string name) => Qualities.Replace(name.ToUpperInvariant(), "");
    public static int Score(Channel c) => (c.Name.Contains("FHD", StringComparison.OrdinalIgnoreCase) ? 2 : 0)
        + (c.CatchupDays > 0 ? 4 : 0) + (c.Name.Contains("HD", StringComparison.OrdinalIgnoreCase) ? 1 : 0);

    // Keep unmatched entries so a temporarily missing station can reappear in its original position.
    public static List<Channel> Resolve(List<Favourite> entries, List<Channel> channels)
    {
        foreach (var c in channels) c.Favourite = false;
        var byId = channels.ToLookup(c => c.Id);
        var byGuide = channels.Where(c => c.EpgId.Length != 0).ToLookup(c => (c.SourceId, c.EpgId.ToUpperInvariant()));
        var byName = channels.ToLookup(c => (c.SourceId, Station(c.Name)));
        List<Channel> found = [];
        for (var i = 0; i < entries.Count; ++i)
        {
            var f = entries[i];
            var name = Station(f.Name);
            var match = byId[f.Id].FirstOrDefault(c => c.SourceId == f.Source &&
                (Station(c.Name) == name || (f.Guide != "" && f.Guide == c.EpgId)));
            match ??= byName[(f.Source, name)].Concat(byGuide[(f.Source, f.Guide.ToUpperInvariant())])
                .Where(c => !c.Favourite).MaxBy(c => Score(c) + (c.Group == f.Group ? 1 : 0) + (c.Name == f.Name ? 10 : 0));
            if (match == null || match.Favourite) continue;
            entries[i] = Favourite.From(match);
            found.Add(match);
            match.Favourite = true;
        }
        return found;
    }

    internal static int NextIndex(Channel c, DateTimeOffset instant)
    {
        int low = 0, high = c.Shows.Count;
        while (low < high)
        {
            int mid = (low + high) / 2;
            if (c.Shows[mid].Start <= instant) low = mid + 1;
            else high = mid;
        }
        return low;
    }

    public static Programme? At(Channel c, DateTimeOffset instant)
    {
        var low = NextIndex(c, instant);
        return low > 0 && c.Shows[low - 1].End > instant ? c.Shows[low - 1] : null;
    }

    public static void Preserve(Library fresh, Library old)
    {
        if (fresh.FailedSections.Contains("films")) fresh.Films = old.Films;
        if (fresh.FailedSections.Contains("series")) fresh.Series = old.Series;
        if (fresh.FailedSections.Contains("channels")) fresh.Channels = old.Channels;
        else if (old.Channels.Count != 0)
        {
            var previous = old.Channels.ToLookup(c => c.EpgId == "" ? c.Id : c.EpgId, StringComparer.OrdinalIgnoreCase);
            var now = DateTimeOffset.Now;
            foreach (var c in fresh.Channels)
            {
                var prior = previous[c.EpgId == "" ? c.Id : c.EpgId].FirstOrDefault();
                if (prior is null || prior == c || prior.Shows.Count == 0) continue;
                if (c.Shows.Count == 0)
                {
                    c.Shows = prior.Shows;
                    continue;
                }
                var start = c.Shows[0].Start;
                var end = c.Shows[^1].End;
                var earliest = now.AddDays(-Math.Clamp(c.CatchupDays, 1, 30));
                if (prior.Shows[^1].End <= end && prior.Shows[0].Start >= start) continue;
                c.Shows = [.. prior.Shows.Where(p => p.End <= start && p.End >= earliest),
                    .. c.Shows, .. prior.Shows.Where(p => p.Start >= end && p.End > now)];
            }
        }
    }
}
