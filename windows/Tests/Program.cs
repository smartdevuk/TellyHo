using TellyHo;

ProviderTests.Run();
PlexSignInTests.Run();
PlexOfflineTests.Run();
OrganiseTests.Run();
UpdateTests.Run();

var layout = new Preferences { Pinned=["Three","One","Two"], GroupOrder=["Sport","Art","Nature","Missing"] };
string[] available=["One","Two","Three","Art","Sport","Nature","News"];
if (!LibraryState.OrderedGroupNames(available,layout).SequenceEqual(["Three","One","Two","Sport","Art","Nature","News"]))
    throw new Exception("Pin order was lost or new groups weren't appended.");
var order = LibraryState.OrderedGroupNames(available,layout);
if (!LibraryState.MoveGroup(layout,available,order,"Two",0) || !layout.Pinned.SequenceEqual(["Two","Three","One"]))
    throw new Exception("Could not move a pinned group to the top.");
if (!LibraryState.MoveGroup(layout,available,["Sport","Nature"],"Sport",2)
    || !layout.GroupOrder.SequenceEqual(["Nature","Art","Sport","Missing","One","Two","Three","News"])
    || !LibraryState.OrderedGroupNames(available,layout).SequenceEqual(["Two","Three","One","Nature","Art","Sport","News"]))
    throw new Exception("A filtered move changed hidden group positions.");
if (LibraryState.MoveGroup(layout,available,LibraryState.OrderedGroupNames(available,layout),"Nature",0))
    throw new Exception("Moved a regular group past the pin boundary.");
Console.WriteLine("Windows updates, Plex sign-in, group sorting and favourites organiser checks passed.");

var now = DateTimeOffset.Now;
var demo = FixtureLibrary.Create(now);
var station = demo.Channels[0];
if (LibraryState.At(station,now)?.Title != "Beyond the Aurora" ||
    LibraryState.At(station,station.Shows[0].Start.AddSeconds(-1)) != null ||
    LibraryState.At(station,station.Shows[^1].End) != null)
    throw new Exception("Schedule lookup failed at a programme boundary.");

var programme = LibraryState.At(station, now)!;
var plan = RecordingPlan.Create(station, programme, now);
var following = RecordingPlan.Create(station, LibraryState.At(station, programme.End), now);
if (!plan.Due(now) || !plan.Due(programme.Start) || plan.Due(programme.End) || following.Due(now)
    || !following.Due(programme.End) || plan.Overlaps(following) || following.Overlaps(plan))
    throw new Exception("Back-to-back recordings should switch at the exact programme boundary.");
var manual = RecordingPlan.Create(station, null, now);
if (manual.Title != station.Name || manual.Start != now || manual.End != now.AddHours(1)
    || !manual.Matches(station, null) || manual.Matches(station, programme) || !plan.Matches(station, programme)
    || plan.Matches(station, null) || (plan with { SourceId = "other" }).Matches(station, programme)
    || (plan with { ChannelName = "reassigned" }).Matches(station, programme))
    throw new Exception("Recording plans must distinguish manual timers and exact guide matches.");
if (!plan.Overlaps(manual) || !manual.Overlaps(plan))
    throw new Exception("Overlapping recording plans were missed.");
manual.Error = "Unavailable";
if (manual.Due(now) || manual.Overlaps(plan) || plan.Overlaps(manual))
    throw new Exception("Failed recordings must not run again or block another plan.");

List<Favourite> favourites = [new("1","a","tv","Alpha HD","Sport"),new("2","a","lost","Missing",""),new("3","a","beta","Beta","")];
var preferred = new Channel { Id="4", SourceId="a", Name="Alpha FHD", EpgId="tv", CatchupDays=3 };
var beta = new Channel { Id="3", SourceId="a", Name="Beta" };
var resolved = LibraryState.Resolve(favourites, [
    new() { Id="1", SourceId="a", Name="Reused ID" },
    new() { Id="9", SourceId="b", Name="Alpha HD" },
    new() { Id="8", SourceId="a", Name="Alpha SD" },beta,preferred]);
if (!resolved.SequenceEqual([preferred,beta]) || favourites[1].Id!="2")
    throw new Exception("Failed to repair favourites in order.");
var next = new Library { Channels = [new() { Id=station.Id, Shows=station.Shows.Take(147).ToList() }] , FailedSections=["films"] };
LibraryState.Preserve(next,demo);
if (next.Channels[0].Shows.Count!=station.Shows.Count || next.Films.Count!=demo.Films.Count)
    throw new Exception("An incomplete refresh removed existing media.");
Console.WriteLine("Provider, schedule, recovery and favourites checks passed.");
