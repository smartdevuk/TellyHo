namespace TellyHo;

internal static class FixtureLibrary
{
    public static Library Create(DateTimeOffset now, string clip = "")
    {
        var names = new[] { "North Star", "Pacific Sport", "Vista", "World Report", "Arc Cinema", "Wild Planet", "Signal Music", "The Workshop", "Orbit", "The Arts", "Garden Life", "Metro Arena", "Luma", "Field Notes", "Studio Nine", "The Current", "Echo", "Kitchen Table", "Overland", "Switch", "Horizons", "Morning Line", "Strata", "Circuit" };
        string[] titles = ["Beyond the Aurora", "Championship semi-final", "The longest way home", "The world tonight", "The last transmission", "The secret life of bees", "Live at the pier", "Custom classics", "Across the Milky Way", "Opening night", "Spring in Sussex", "Final whistle", "The blue hour", "After dark", "Weekend away", "Around the world in sixty", "Night flight", "A taste of Naples", "Windward", "Second wave", "Into the deep", "News desk", "Mountains of the Moon", "The sound of speed"];
        string[] groups = ["Entertainment", "Sport", "Travel", "News", "Cinema", "Nature", "Music", "Lifestyle"];
        var lib = new Library();
        var halfHour = DateTimeOffset.FromUnixTimeSeconds(now.ToUnixTimeSeconds() / 1800 * 1800);
        for (int i = 0; i < names.Length; ++i)
        {
            var c = new Channel { Id = $"demo:{i}", Name = names[i], SourceId = "", Group = groups[i % 8], CatchupDays = i % 3 == 1 ? 0 : 3, Url = clip };
            int duration = 30 + (i * 5 + 1) % 3 * 15;
            for (int j = -144; j < 144; ++j)
            {
                var start = halfHour.AddMinutes(j * duration);
                var title = titles[(i + 7 * j + 1200) % titles.Length];
                c.Shows.Add(new()
                {
                    Start = start,
                    End = start.AddMinutes(duration),
                    Title = title,
                    Poster = i == 0 ? "art:preview" : "",
                    Description = title == titles[0] ? "Follow the northern lights from the edge of space as a solar storm sweeps across the Arctic." :
                    $"{c.Name} presents {title}."
                });
            }
            lib.Channels.Add(c);
        }
        for (int i = 0; i < 12; i++)
        {
            string[] art = ["preview", "home", "films", "series", "guide", "offline"];
            var item = new MediaItem
            {
                Id = $"clip{i}",
                SourceId = "",
                Title = titles[i + 8],
                Kind = i < 6 ? "film" : "series",
                Poster = "art:" + art[i % 6],
                Url = clip,
                Year = (2026 - i % 4).ToString(),
                Group = groups[i % 8],
                Description = "Preview the desktop player with a short, locally generated animation.",
                Added = 100 - i
            };
            (i < 6 ? lib.Films : lib.Series).Add(item);
        }
        return lib;
    }
}
