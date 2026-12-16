using System.Globalization;
using System.Text.Json.Serialization;

namespace TellyHo;

public sealed class Source
{
    public string Id { get; set; } = Guid.NewGuid().ToString("N");
    public string Kind { get; set; } = "Xtream";
    public string Name { get; set; } = "";
    public string Url { get; set; } = "";
    public string Username { get; set; } = "";
    public string Password { get; set; } = "";
    public string PlexProfile { get; set; } = "";
    public string PlexProfileId { get; set; } = "";
    public string PlexServerId { get; set; } = "";
    public string PlexAccountToken { get; set; } = "";
    public string[] PlexDeniedDownloadSections { get; set; } = [];
    public string UserAgent { get; set; } = "";
    public string GuideUrl { get; set; } = "";
    public string TimeZone { get; set; } = "UTC";
    public DateTimeOffset Updated { get; set; }
    public bool NeedsAttention { get; set; }
    public Source Copy() => (Source)MemberwiseClone();
}

public sealed class Channel
{
    public string Id { get; set; } = "";
    public string Key { get; set; } = "";
    public string SourceId { get; set; } = "";
    public string Name { get; set; } = "";
    public string Group { get; set; } = "";
    public string Logo { get; set; } = "";
    public string Url { get; set; } = "";
    public string EpgId { get; set; } = "";
    public string CatchupTemplate { get; set; } = "";
    public int CatchupDays { get; set; }
    [JsonIgnore] public bool Favourite { get; set; }
    public List<Programme> Shows { get; set; } = [];
}

public sealed class Programme
{
    public string Title { get; set; } = "";
    public string Description { get; set; } = "";
    public string Poster { get; set; } = "";
    public DateTimeOffset Start { get; set; }
    public DateTimeOffset End { get; set; }
}

public sealed class MediaItem
{
    public string Id { get; set; } = "";
    public string SourceId { get; set; } = "";
    public string Key { get; set; } = "";
    public string Title { get; set; } = "";
    public string Kind { get; set; } = "film";
    public string Poster { get; set; } = "";
    public string Group { get; set; } = "";
    public string Description { get; set; } = "";
    public string Year { get; set; } = "";
    public string Url { get; set; } = "";
    public string Rating { get; set; } = "";
    public int ImdbRating { get; set; }
    internal bool CheckedPlexRatings { get; set; }
    public string ParentId { get; set; } = "";
    public int Season { get; set; }
    public int Episode { get; set; }
    public long Added { get; set; }
    [JsonIgnore(Condition = JsonIgnoreCondition.WhenWritingNull)]
    public List<MediaItem>? PlaylistEpisodes { get; set; }

    internal static int RatingTenths(string? text)
    {
        if (text is not { Length: > 0 and <= 32 } ||
            !decimal.TryParse(text.Trim().Replace(',', '.'), NumberStyles.AllowDecimalPoint, CultureInfo.InvariantCulture, out var score) ||
            score is < 1 or > 10) return 0;
        return (int)decimal.Round(score * 10, MidpointRounding.AwayFromZero);
    }

    internal string RatingLabel(string? provider)
    {
        if (ImdbRating is >= 10 and <= 100) return FormattableString.Invariant($"IMDb {ImdbRating / 10m:0.0}");
        // Plex uses a ten-point scale. An unlabelled playlist score can be out of five or ten.
        int score = provider == "Plex" ? RatingTenths(Rating) : 0;
        return score == 0 ? "" : FormattableString.Invariant($"Plex {score / 10m:0.0}");
    }
}

public sealed class Library
{
    public List<Channel> Channels { get; set; } = [];
    public List<MediaItem> Films { get; set; } = [];
    public List<MediaItem> Series { get; set; } = [];
    public List<string> Warnings { get; set; } = [];
    public List<string> FailedSections { get; set; } = [];
}
