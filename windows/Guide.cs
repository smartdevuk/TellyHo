using System.Windows;
using System.Windows.Controls;
using System.Windows.Controls.Primitives;
using System.Windows.Input;
using System.Windows.Media;

namespace TellyHo;

public partial class Shell
{
    DateTimeOffset anchor => Guide.CursorTime;
    void Jump(DateTimeOffset time)
    {
        Guide.GoTo(time);
        Guide.Focus();
    }
    void PickDate()
    {
        var cal = new Calendar { SelectedDate = anchor.Date, DisplayDate = anchor.Date, FirstDayOfWeek = DayOfWeek.Monday };
        var popup = new Popup { Child = cal, PlacementTarget = Today, Placement = PlacementMode.Bottom, StaysOpen = false };
        cal.SelectedDatesChanged += (_, _) =>
        {
            if (cal.SelectedDate is { } date) { popup.IsOpen = false; Jump(new DateTimeOffset(date + anchor.TimeOfDay)); }
        };
        popup.IsOpen = true;
    }

    void ShowDetails()
    {
        Today.Content = anchor.ToString("ddd d MMM");
        var c = Guide.SelectedChannel;
        var p = Guide.SelectedProgramme;
        var now = DateTimeOffset.Now;
        bool future = p?.Start > now, past = p?.End <= now;
        GuideActions.Children.Clear();
        string state = future ? "UPCOMING" : past ? "CATCH-UP" : "ON AIR";
        var archive = c != null && p != null ? Replay(c, p) : null;
        if (past && archive == null) state = "EARLIER";
        DetailLine.Text = c == null ? "TV GUIDE" : $"{state}    /    {c.Name}";
        Headline.Text = p?.Title ?? c?.Name ?? (channels.Count == 0 ? "Add your live TV provider" : "No matches");
        Headline.ToolTip = Headline.Text;
        Timing.Text = p != null ? $"{p.Start.ToLocalTime():ddd d MMM}    •    {p.Start.ToLocalTime():HH:mm} – {p.End.ToLocalTime():HH:mm}    •    {(int)(p.End - p.Start).TotalMinutes} min" +
            (!future && !past ? $"    /    {Math.Ceiling((p.End - now).TotalMinutes)} min left" : "") : c?.Group ?? "";
        Synopsis.Text = c == null ? (channels.Count == 0 ? "Connect an Xtream or M3U playlist to use your guide." : "Try another group or switch off Catch-up.") :
            p?.Description is { Length: > 0 } description ? description : p == null ? "No programme information available." : c.Group;
        Synopsis.ToolTip = Synopsis.Text;

        Still.Source = Art.Local("home");
        if (p?.Poster.Length > 0)
        {
            var image = Art.Get(p.Poster, 480, () =>
            {
                if (Guide.SelectedProgramme == p && Art.Get(p.Poster, 480) is { } found) Still.Source = found;
            });
            if (image != null) Still.Source = image;
        }
        PreviewCaption.Text = c == null ? "" : c.Name.ToUpperInvariant();
        Cover.ToolTip = past ? "Open programme" : "Watch live";
        PlayBadge.Visibility = c == null ? Visibility.Hidden : Visibility.Visible;
        if (c == null)
        {
            GuideActions.Children.Add(ButtonFor(channels.Count == 0 ? "Add provider" : "All channels", () =>
            {
                if (channels.Count == 0) EditSource();
                else { prefs.ReplayOnly = false; SelectGroup(""); }
            }, "Primary"));
            return;
        }

        Button ActionButton(string glyph, string title, Action onClick, string? style = null, string? hint = null)
        {
            var b = ButtonFor("", onClick, style, hint ?? title);
            var line = Row();
            line.Children.Add(Icon(glyph, 14));
            if (title != "") line.Children.Add(new TextBlock { Text = title, Margin = new Thickness(8, 0, 0, 0) });
            b.Content = line;
            b.Padding = new Thickness(11, 6, 11, 6);
            GuideActions.Children.Add(b);
            return b;
        }
        if (future && p != null)
            ActionButton("\uEA8F", HasReminder(c, p) ? "Remove reminder" : "Remind me", () => ReminderFor(c, p), "Primary");
        else if (past && archive != null)
            ActionButton("\uE768", "Watch catch-up", () => PlayMedia(archive), "Primary");
        else
            ActionButton("\uE768", IsLive(c) ? "Full screen" : "Watch live", () => PlayChannel(c), "Primary");
        if (future || (past && archive != null)) ActionButton("\uE768", "Live", () => PlayChannel(c));
        if (!future && !past && archive != null) ActionButton("\uE72C", "Restart", () => PlayMedia(archive));
        if (prefs.Group != Favs)
        {
            var fav = ActionButton(c.Favourite ? "\uEB52" : "\uEB51", "", () => ToggleFavourite(c), null, c.Favourite ? "Remove favourite (H)" : "Add favourite (H)");
            if (c.Favourite) fav.Foreground = Mint;
        }
        ActionButton("\uE712", "", () => Actions(GuideActions), null, "More actions");
    }

    bool HasReminder(Channel c, Programme p) => prefs.Reminders.Any(r => r.ChannelId == c.Id && r.Start == p.Start);
    void ReminderFor(Channel c, Programme p)
    {
        bool remove = prefs.Reminders.RemoveAll(r => r.ChannelId == c.Id && r.Start == p.Start) > 0;
        if (!remove) prefs.Reminders.Add(new Reminder(c.Id, p.Title, p.Start));
        Bell.Foreground = prefs.Reminders.Count == 0 ? White : Mint;
        Toast(remove ? "Reminder removed" : "Reminder set. Keep Telly Ho! open to be notified.");
        Save();
        ShowDetails();
    }
    MediaItem? Replay(Channel c, Programme p)
    {
        var source = SourceFor(c.SourceId);
        string? url = source != null ? Providers.CatchupUrl(source, c, p) : null;
        if (url == null) return null;
        return new MediaItem
        {
            Id = c.Id + "-" + p.Start.ToUnixTimeSeconds(),
            Title = p.Title,
            Kind = "catchup",
            SourceId = c.SourceId,
            Group = c.Name,
            Url = url,
            Poster = p.Poster,
            Description = p.Description
        };
    }
    void ActivateListing()
    {
        if (Guide.SelectedChannel is not { } c) return;
        var p = Guide.SelectedProgramme;
        if (p == null || p.Start <= DateTimeOffset.Now && p.End > DateTimeOffset.Now) PlayChannel(c);
        else if (p.End <= DateTimeOffset.Now && Replay(c, p) is { } item) PlayMedia(item);
        else Actions(GuideActions);
    }

    void ToggleFavourite(Channel c)
    {
        if (!c.Favourite) prefs.Favourites.Add(Favourite.From(c));
        else prefs.Favourites.RemoveAll(f => f.Id == c.Id);
        favourites = LibraryState.Resolve(prefs.Favourites, channels);
        if (favourites.Count == 0 && prefs.Group == Favs) prefs.Group = "";
        Save();
        Filter();
        Toast(c.Favourite ? $"{c.Name} added to favourites" : $"{c.Name} removed from favourites");
    }
    void Actions(FrameworkElement target, bool mouse = false)
    {
        if (Guide.SelectedChannel is not { } c) return;
        var p = Guide.SelectedProgramme;
        var m = Menu(target, mouse);
        Option(m, "Watch " + c.Name + " live", () => PlayChannel(c));
        if (p == null || p.End > DateTimeOffset.Now) RecordingOption(m, c, p);
        if (p != null)
        {
            if (p.Start > DateTimeOffset.Now)
                Option(m, HasReminder(c, p) ? "Remove reminder" : "Remind me", () => ReminderFor(c, p));
            else if (Replay(c, p) is { } item)
            {
                Option(m, p.End > DateTimeOffset.Now ? "Watch from start" : "Watch catch-up", () => PlayMedia(item));
                if (p.End <= DateTimeOffset.Now) Option(m, "Save offline", () => Download(item));
            }
            else if (p.End <= DateTimeOffset.Now)
                Option(m, "Catch-up unavailable", () => Toast("No replay link for this programme."));
            Option(m, "Programme details", () =>
            {
                var d = Dialog(p.Title, 535, 340, out var body);
                var stack = new StackPanel();
                stack.Children.Add(Text($"{c.Name}    •    {p.Start.ToLocalTime():ddd d MMM, HH:mm} – {p.End.ToLocalTime():HH:mm}", 14, Mint));
                stack.Children.Add(Text(p.Description.Length == 0 ? "No description available." : p.Description, 16, White));
                body.Children.Add(new ScrollViewer { Content = stack, VerticalScrollBarVisibility = ScrollBarVisibility.Auto });
                d.ShowDialog();
            });
        }
        Option(m, c.Favourite ? "Remove from favourites" : "Add to favourites", () => ToggleFavourite(c));
        Option(m, "Organise favourites", ManageFavourites);
        var station = LibraryState.Station(c.Name);
        foreach (var other in channels.Where(o => o != c && (station == LibraryState.Station(o.Name) || c.EpgId.Length > 0 && c.EpgId == o.EpgId)).OrderByDescending(LibraryState.Score).Take(6))
            Option(m, $"Try {other.Name}  ·  {SourceFor(other.SourceId)?.Name}", () => PlayChannel(other));
        m.IsOpen = true;
    }
}
