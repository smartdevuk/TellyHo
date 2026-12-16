using System.Globalization;
using System.IO;
using System.IO.Compression;
using System.Net;
using System.Net.Http;
using System.Text;

namespace TellyHo;

public static class ProviderTests
{
    public static void Run()
    {
        PlaylistAndGuideAsync().GetAwaiter().GetResult();
        PlaylistVideosAsync().GetAwaiter().GetResult();
        XtreamAsync().GetAwaiter().GetResult();
        PlexAsync().GetAwaiter().GetResult();
        PlexOfflineLibraryAccessAsync().GetAwaiter().GetResult();
        PlexBrowseRatingsAsync().GetAwaiter().GetResult();
        InvalidResponsesAsync().GetAwaiter().GetResult();
        OfflineTransferAsync().GetAwaiter().GetResult();
    }

    private static void Check(bool condition, string message)
    {
        if (!condition)
        {
            throw new InvalidOperationException(message);
        }
    }

    private sealed class Handler(Func<HttpRequestMessage, HttpResponseMessage> respond) : HttpMessageHandler
    {
        protected override Task<HttpResponseMessage> SendAsync(HttpRequestMessage request, CancellationToken cancellationToken) =>
            Task.FromResult(respond(request));
    }

    private sealed class TransferProgress : IProgress<double>
    {
        public List<double> Values { get; } = [];
        public void Report(double value) => Values.Add(value);
    }

    private sealed class UnknownLength(byte[] bytes, CancellationTokenSource? cancel = null) : MemoryStream(bytes)
    {
        public override bool CanSeek => false;
        public override ValueTask<int> ReadAsync(Memory<byte> buffer, CancellationToken cancellationToken = default)
        {
            if (Position != 0) cancel?.Cancel();
            return base.ReadAsync(buffer, cancellationToken);
        }
    }

    private static async Task OfflineTransferAsync()
    {
        var source = new Source { Kind = "Xtream", UserAgent = "TV/3" };
        var item = new MediaItem
        {
            Id = "film:123", SourceId = source.Id, Kind = "film", Title = "Film",
            Url = "https://video.example/secret/123", Poster = "https://poster.example/?token=secret"
        };
        byte[] video = new byte[2048];
        "ftyp"u8.CopyTo(video.AsSpan(4));
        string folder = Directory.CreateTempSubdirectory("tellyho-tests-").FullName;
        try
        {
            int requests = 0;
            using var client = new HttpClient(new Handler(request =>
            {
                Check(request.Headers.UserAgent.ToString() == "TV/3", "Download user agent missing.");
                if (requests++ == 0)
                {
                    return new(HttpStatusCode.Redirect) { Headers = { Location = new Uri("https://cdn.example/content.exe") } };
                }
                return new(HttpStatusCode.OK) { Content = new ByteArrayContent(video) };
            }));
            var progress = new TransferProgress();
            var saved = await OfflineTransfer.SaveAsync(source, item, progress, default, client, folder);
            Check(requests == 2 && saved.FileName.EndsWith(".mp4") && Guid.TryParseExact(saved.FileName[..^4], "N", out _)
                && saved.Item.Url == "" && saved.Item.Poster == "" && saved.Item.Id == item.Id && item.Url.Contains("secret"),
                "Offline metadata or file name is unsafe.");
            string path = Path.Combine(folder, saved.FileName);
            Check(saved.Bytes == video.Length && saved.AccessibleTo(null) && saved.Matches(source, item)
                && File.ReadAllBytes(path).SequenceEqual(video) && progress.Values.First() == 0 && progress.Values.Last() == 1,
                "Offline download did not complete.");
            File.Delete(path);
            Check(!saved.Matches(source, new MediaItem { Id = item.Id, SourceId = source.Id, Title = "Reassigned title" }),
                "A provider reusing an ID must not link an unrelated film to a saved file.");

            using var cancellation = new CancellationTokenSource();
            using var interrupted = new HttpClient(new Handler(_ => new(HttpStatusCode.OK)
            {
                Content = new StreamContent(new UnknownLength(video, cancellation))
            }));
            var interruptedProgress = new TransferProgress();
            try
            {
                await OfflineTransfer.SaveAsync(source, item, interruptedProgress, cancellation.Token, interrupted, folder);
                throw new InvalidOperationException("Cancelled download completed.");
            }
            catch (OperationCanceledException)
            {
                Check(interruptedProgress.Values.SequenceEqual([-1d]) && !Directory.EnumerateFiles(folder).Any(),
                    "Unknown-size progress or cancellation cleanup failed.");
            }

            async Task Reject(HttpResponseMessage response)
            {
                int count = 0;
                using var invalid = new HttpClient(new Handler(_ => { count++; return response; }));
                try
                {
                    await OfflineTransfer.SaveAsync(source, item, new TransferProgress(), default, invalid, folder);
                    throw new InvalidOperationException("Invalid file was saved.");
                }
                catch (ProviderException error)
                {
                    Check(count <= 1 && !error.ToString().Contains("secret") && !Directory.EnumerateFiles(folder).Any(),
                        "Unsafe redirect, credential leak or unfinished download.");
                }
                finally
                {
                    response.Dispose();
                }
            }

            await Reject(new(HttpStatusCode.Redirect) { Headers = { Location = new Uri("file:///forbidden") } });
            await Reject(new(HttpStatusCode.Redirect) { Headers = { Location = new Uri("http://video.example/downgrade") } });
            await Reject(new(HttpStatusCode.PartialContent) { Content = new ByteArrayContent(video) });
            await Reject(Ok("<html>Login required</html>"));
            await Reject(new(HttpStatusCode.OK) { Content = new ByteArrayContent(Encoding.UTF8.GetBytes("#EXTM3U\n".PadRight(2048))) });
            await Reject(new(HttpStatusCode.OK) { Content = new ByteArrayContent(video) { Headers = { ContentLength = video.Length + 100 } } });
            await Reject(new(HttpStatusCode.OK) { Content = new ByteArrayContent(video) { Headers = { ContentLength = long.MaxValue } } });
            source.Kind = "Plex";
            await Reject(new(HttpStatusCode.OK) { Content = new ByteArrayContent(video) });
        }
        finally
        {
            Directory.Delete(folder);
        }
    }

    private static HttpResponseMessage Ok(string body) => new(HttpStatusCode.OK) { Content = new StringContent(body) };

    private static HttpResponseMessage Gzip(string body)
    {
        using var bytes = new MemoryStream();
        using (var gzip = new GZipStream(bytes, CompressionMode.Compress, leaveOpen: true))
        {
            gzip.Write(Encoding.UTF8.GetBytes(body));
        }
        return new(HttpStatusCode.OK) { Content = new ByteArrayContent(bytes.ToArray()) };
    }

    private static readonly DateTimeOffset Start = DateTimeOffset.FromUnixTimeSeconds(DateTimeOffset.UtcNow.ToUnixTimeSeconds() / 60 * 60 - 7200);

    private static string Guide()
    {
        string Stamp(int minutes) => Start.AddMinutes(minutes).ToOffset(TimeSpan.FromMinutes(330)).ToString("yyyyMMddHHmmss", CultureInfo.InvariantCulture) + " +0530";
        return $"""
            <!DOCTYPE tv SYSTEM "xmltv.dtd">
            <tv>
              <programme channel="uk" start="{Stamp(600)}" stop="{Stamp(660)}"><title>Future</title></programme>
              <programme channel="ignore" start="{Stamp(0)}" stop="{Stamp(60)}"><title>Other</title></programme>
              <programme channel="UK" start="{Stamp(0)}" stop="{Stamp(60)}"><title>News &amp; weather</title><desc><![CDATA[Headlines]]></desc><icon src="https://image.example/logo.png"/></programme>
              <programme channel="uk" start="{Stamp(15)}" stop="{Stamp(10)}"><title>Broken</title></programme>
            </tv>
            """;
    }

    private static async Task PlaylistAndGuideAsync()
    {
        var source = new Source { Kind = "M3U", Url = "https://playlist.example/list.m3u", UserAgent = "TV/3" };
        const string playlist = """
            #EXTM3U x-tvg-url="guide.xml.gz"
            #EXTINF:-1 group-title="News, UK" tvg-id="uk" catchup-days="2" catchup-source="https://archive.example/start/{utc}/{duration}",News, live
            https://video.example/account/secret
            #EXTINF:-1 tvg-id="uk",Duplicate
            https://video.example/account/secret
            #EXTINF:-1,Invalid
            file:///C:/invalid
            #EXTINF:-1 tvg-id="uk",Channel HD
            #EXTGRP:HD
            hd.m3u8
            """;
        int attempts = 0;
        using var client = new HttpClient(new Handler(request =>
        {
            Check(request.Headers.UserAgent.ToString() == "TV/3", "Provider user agent missing.");
            if (request.RequestUri!.AbsolutePath == "/guide.xml.gz")
            {
                return Gzip(Guide());
            }
            return attempts++ == 0 ? new(HttpStatusCode.ServiceUnavailable) : Ok(playlist);
        }));
        var library = await Providers.ImportAsync(source, null, default, client);
        Check(attempts == 2 && library.Channels.Count == 2 && library.Warnings.Count == 0, "Playlist retry, duplicate or URL handling failed.");
        var channel = library.Channels[0];
        Check(channel.Name == "News, live" && channel.Group == "News, UK" && !channel.Id.Contains("secret"), "Playlist attributes or key are incorrect.");
        Check(library.Channels[1].Url == "https://playlist.example/hd.m3u8" && library.Channels[1].Group == "HD", "Relative stream failed.");
        var show = channel.Shows.First();
        Check(channel.Shows.Count == 2 && show.Start == Start && show.Title == "News & weather" && show.Description == "Headlines"
            && show.Poster == "https://image.example/logo.png" && library.Channels[1].Shows.Count == 2, "Guide mapping, ordering or time offset failed.");
        Check(Providers.CatchupUrl(source, channel, show) == $"https://archive.example/start/{Start.ToUnixTimeSeconds()}/3600"
            && Providers.CatchupUrl(source, channel, channel.Shows.Last()) == null, "Playlist catch-up failed.");
    }

    private static async Task PlaylistVideosAsync()
    {
        var source = new Source { Kind = "M3U", Url = "https://playlist.example/list.m3u" };
        const string videos = """
            #EXTM3U x-tvg-url="guide.xml.gz"
            #EXTINF:-1 tvg-logo="poster.jpg" group-title="Drama",Moonrise
            videos/101.MKV?token=secret
            #EXTINF:-1,Duplicate
            videos/101.MKV?token=secret
            #EXTINF:-1 group-title="Box sets",Night Sky S02E01 - Orbit
            series/user/secret/31.mp4
            #EXTINF:-1 tvg-logo="sky.jpg",Night Sky S01 E03
            #EXTGRP:Box sets
            videos/sky03.mp4
            #EXTINF:-1 tvg-type="episode" series-name="Night Sky" season="1" episode="2" group-title="Box sets",First light
            play/12
            """;
        int requests = 0;
        using var client = new HttpClient(new Handler(_ => { requests++; return Ok(videos); }));
        var library = await Providers.ImportAsync(source, null, default, client);
        var film = library.Films.Single();
        Check(library.Channels.Count == 0 && film.Kind == "film" && film.Title == "Moonrise" && film.Group == "Drama"
            && film.Url == "https://playlist.example/videos/101.MKV?token=secret" && film.Poster == "https://playlist.example/poster.jpg"
            && !film.Id.Contains("secret"), "A film-only or mixed VOD playlist did not preserve the file and metadata.");
        var series = library.Series.Single();
        var episodes = await Providers.EpisodesAsync(source, series, default, client);
        Check(requests == 1 && series.Title == "Night Sky" && series.Poster == "https://playlist.example/sky.jpg"
            && episodes.Select(e => (e.Season, e.Episode, e.Title)).SequenceEqual([(1, 2, "First light"), (1, 3, "Episode 3"), (2, 1, "Orbit")])
            && episodes.All(e => e.Kind == "episode" && e.SourceId == source.Id && e.ParentId == series.Id && !e.Id.Contains("secret"))
            && episodes[2].Url == "https://playlist.example/series/user/secret/31.mp4", "Playlist episodes were not grouped and ordered locally.");

        const string live = """
            #EXTINF:-1 group-title="Movies",Movie Channel
            channel.ts
            #EXTINF:-1,Live S01E03
            live/news.mp4
            #EXTINF:-1 tvg-type="live",Sports
            sports.mp4
            #EXTINF:-1 catchup-days="2" catchup-source="https://archive.example/{utc}",Archive
            archive.mp4
            #EXTINF:-1,Streaming
            series/stream.m3u8
            """;
        using var mixedClient = new HttpClient(new Handler(_ => Ok(videos + "\n" + live)));
        var mixed = await Providers.ImportAsync(source, null, default, mixedClient);
        Check(mixed.Channels.Count == 5 && mixed.Channels[3].CatchupDays == 2
            && mixed.Films.Single().Id == film.Id && mixed.Series.Single().Id == series.Id,
            "Mixed playlists must preserve live channels and catch-up and keep stable video identities.");

        using var hls = new HttpClient(new Handler(_ => Ok("#EXTM3U\n#EXT-X-TARGETDURATION:6\n#EXTINF:6,\nfragment.mp4")));
        try
        {
            await Providers.ImportAsync(source, null, default, hls);
            throw new InvalidOperationException("A streamed fragment was imported as a film.");
        }
        catch (ProviderException error)
        {
            Check(error.Message.Contains("HLS"), "An HLS stream must be identified as a stream.");
        }
    }

    private static async Task XtreamAsync()
    {
        var source = new Source { Url = "https://tv.example:8080/", Username = "name +", Password = "p&ss" };
        bool broken = false;
        string channels = "[" + string.Join(",", Enumerable.Range(1, 13000).Select(id =>
            $$"""{"stream_id":{{id}},"name":"Live {{id}}","category_id":"1","epg_channel_id":"uk","tv_archive":1,"tv_archive_duration":"5"}""")) + "]";
        using var client = new HttpClient(new Handler(request =>
        {
            string query = request.RequestUri!.Query;
            Check(query.Contains("username=name%20%2B&password=p%26ss"), "Xtream credentials were not correctly escaped.");
            if (request.RequestUri.AbsolutePath == "/xmltv.php")
            {
                return Ok(Guide());
            }
            if (query.Contains("_categories"))
            {
                return Ok("""[{"category_id":1,"category_name":"UK"}]""");
            }
            if (query.Contains("get_live_streams"))
            {
                return Ok(channels);
            }
            if (query.Contains("get_vod_streams"))
            {
                return Ok(broken ? """[{"stream_id":9},""" : """
                    [{"stream_id":1,"name":"Film","container_extension":"../exe","added":"123","imdb_rating":"7,8","rating":4.2}]
                    """);
            }
            if (query.Contains("get_series_info"))
            {
                return Ok("""{"episodes":{"2":[{"id":"15","episode_num":4,"container_extension":"mkv","info":{"plot":"Synopsis"}}],"1":[{"id":9,"episode_num":1}]}}""");
            }
            if (query.Contains("get_series"))
            {
                return Ok("""[{"series_id":"1","name":"Series","imdb_id":"tt1234567","rating":9,"imdb_score":11}]""");
            }
            return Ok("""{"user_info":{"auth":1,"status":"Active"},"server_info":{"timezone":"Asia/Tokyo"}}""");
        }));
        var library = await Providers.ImportAsync(source, null, default, client);
        Check(library.Channels.Count == 13000 && library.Warnings.Count == 0, "Large Xtream catalogue failed.");
        var channel = library.Channels[0];
        Check(channel.Group == "UK" && channel.CatchupDays == 5 && channel.Url.EndsWith("/live/name%20%2B/p%26ss/1.m3u8"), "Xtream live mapping failed.");
        string stamp = Start.AddHours(9).ToString("yyyy-MM-dd':'HH-mm", CultureInfo.InvariantCulture);
        Check(Providers.CatchupUrl(source, channel, channel.Shows.First())?.EndsWith($"/60/{stamp}/1.ts") == true, "Provider time zone was not applied.");
        Check(Providers.CatchupUrl(new Source(), channel, channel.Shows.First()) == null, "Cross-source archive was accepted.");
        var film = library.Films.Single();
        Check(film.Url.EndsWith("/1.mp4") && film.Added == 123 && film.Id != channel.Id, "Film metadata or safe extension failed.");
        var series = library.Series.Single();
        Check(film.RatingLabel("Xtream") == "IMDb 7.8", "Explicit Xtream IMDb score missing on a film.");
        Check(series.RatingLabel("Xtream") == "", "An invalid score or unnamed provider rating was shown as IMDb.");
        var episodes = await Providers.EpisodesAsync(source, series, default, client);
        Check(episodes[0].Season == 1 && episodes[1].Season == 2 && episodes[1].Episode == 4 && episodes[1].ParentId == series.Id
            && episodes[1].Url.EndsWith("/series/name%20%2B/p%26ss/15.mkv"), "Xtream episode ordering or URL failed.");
        broken = true;
        var partial = await Providers.ImportAsync(source, null, default, client);
        Check(partial.FailedSections.SequenceEqual(["films"]) && partial.Films.Count == 0 && partial.Channels.First().Id == channel.Id,
            "A truncated catalogue replaced an intact section or published partial data.");
    }

    private static async Task PlexAsync()
    {
        var source = new Source { Kind = "Plex", Url = "https://plex.example:32400", Password = "sample+token" };
        using var client = new HttpClient(new Handler(request =>
        {
            Check(request.Headers.GetValues("X-Plex-Token").Single() == source.Password && request.RequestUri!.Query.IndexOf("token", StringComparison.OrdinalIgnoreCase) == -1,
                "Unexpected Plex authentication.");
            return request.RequestUri!.AbsolutePath switch
            {
                "/library/sections" => Ok("""<MediaContainer><Directory key="1" title="Films" type="movie"/><Directory key="2" title="TV" type="show"/></MediaContainer>"""),
                "/library/sections/1/all" when request.RequestUri.Query.Contains("Start=0") => Ok("""
                    <MediaContainer totalSize="2"><Video type="movie" ratingKey="42" title="Cinema" thumb="/library/metadata/42/thumb/55" rating="6">
                      <Rating image="themoviedb://image.rating" value="7.6"/>
                      <Rating image="imdb://image.rating" value="8.2"/>
                      <Media><Part key="/library/parts/10/55/movie.mp4"/></Media></Video></MediaContainer>
                    """),
                "/library/sections/1/all" => Ok("""
                    <MediaContainer totalSize="2" offset="1"><Video type="movie" ratingKey="31" title="Other" thumb="//foreign.example/thumb"
                        audienceRating="6.234" audienceRatingImage="themoviedb://image.rating" userRating="9">
                      <Media><Part key="/library/parts/31/other.mp4"/></Media></Video></MediaContainer>
                    """),
                "/library/sections/2/all" => Ok("""
                    <MediaContainer><Directory type="show" ratingKey="10" title="Series" rating="8"
                        audienceRating="7" audienceRatingImage="imdb://image.rating"/></MediaContainer>
                    """),
                "/library/metadata/10/allLeaves" => Ok("""
                    <MediaContainer><Video type="episode" ratingKey="70" title="Pilot" index="1" parentIndex="2">
                      <Media><Part key="/library/parts/70/episode.mkv"/></Media></Video></MediaContainer>
                    """),
                _ => throw new InvalidOperationException("Unexpected Plex request.")
            };
        }));
        var library = await Providers.ImportAsync(source, null, default, client);
        Check(library.Films.Count == 2 && library.Films[0].Url == source.Url + "/library/parts/10/55/movie.mp4?X-Plex-Token=sample%2Btoken"
            && library.Films[1].Poster == "", "Plex pagination or resource URL failed.");
        var series = library.Series.Single();
        Check(library.Films[0].RatingLabel("Plex") == "IMDb 8.2", "The catalogue lost an explicit IMDb score.");
        Check(library.Films[1].RatingLabel("Plex") == "Plex 6.2", "An audience score was misattributed to IMDb.");
        Check(series.RatingLabel("Plex") == "IMDb 7.0", "Plex IMDb audience score was missing or confused with a critic score.");
        var episode = (await Providers.EpisodesAsync(source, series, default, client)).Single();
        Check(episode.ParentId == series.Id && episode.Episode == 1 && episode.Season == 2, "Plex episode mapping failed.");
    }

    private static async Task PlexOfflineLibraryAccessAsync()
    {
        var source = new Source
        {
            Kind = "Plex", Url = "https://plex.example", Password = "token",
            PlexProfileId = "12", PlexServerId = "server", PlexDeniedDownloadSections = ["3", "4"]
        };
        var film = new SavedVideo(new MediaItem { Title = "Film" }, "movie.mkv", DateTimeOffset.UnixEpoch)
        {
            PlexProfileId = "12", PlexServerId = "server", PlexSectionId = "1", PlexKey = "42"
        };
        var refreshed = source.Copy();
        using var client = new HttpClient(new Handler(request => request.RequestUri!.AbsolutePath switch
        {
            "/library/sections" => Ok("""
                <MediaContainer allowSync="0">
                  <Directory key="1" type="movie" allowSync="0"/>
                  <Directory key="2" type="show" allowSync="false"/>
                  <Directory key="3" type="show" allowSync="true"/>
                  <Directory key="4" type="show"/>
                  <Directory key="5" type="show"/>
                </MediaContainer>
                """),
            "/library/sections/1/all" => Ok("""
                <MediaContainer><Video type="movie" ratingKey="42" title="Film">
                  <Media><Part key="/library/parts/10/55/file.mkv"/></Media></Video></MediaContainer>
                """),
            "/library/sections/2/all" or "/library/sections/3/all" or "/library/sections/4/all" or "/library/sections/5/all"
                => Ok("<MediaContainer/>"),
            _ => throw new InvalidOperationException("Unexpected Plex refresh request.")
        }));

        var library = await Providers.ImportAsync(refreshed, null, default, client);

        Check(film.Matches(source, library.Films.Single()), "Refreshing a copy changed the original profile before the refresh was accepted.");
        Check(film.IsDownloadDenied(refreshed) && !film.AccessibleTo(refreshed) && !film.Matches(refreshed, library.Films.Single()),
            "An explicitly revoked film was still offered for offline playback.");
        Check(!(film with { PlexSectionId = "2" }).AccessibleTo(refreshed), "A revoked TV library stayed available.");
        Check((film with { PlexSectionId = "3" }).AccessibleTo(refreshed), "Restoring downloads did not unlock a saved video.");
        Check(!(film with { PlexSectionId = "4" }).AccessibleTo(refreshed), "A missing flag cleared an existing denial.");
        Check((film with { PlexSectionId = "5" }).AccessibleTo(refreshed), "A collection flag locked an unrelated library.");
        Check(!(film with { PlexProfileId = "20" }).IsDownloadDenied(refreshed)
            && !(film with { PlexServerId = "another" }).IsDownloadDenied(refreshed),
            "A library denial affected a different profile or server.");

        using var unavailable = new HttpClient(new Handler(_ => new(HttpStatusCode.Forbidden)));
        try
        {
            await Providers.ImportAsync(refreshed, null, default, unavailable);
            throw new InvalidOperationException("An unavailable Plex catalogue was unexpectedly imported.");
        }
        catch (ProviderException)
        {
            Check(!film.AccessibleTo(refreshed) && (film with { PlexSectionId = "3" }).AccessibleTo(refreshed),
                "A failed refresh changed offline permissions.");
        }
    }

    private static async Task PlexBrowseRatingsAsync()
    {
        var source = new Source { Kind = "Plex", Url = "https://plex.example:32400", Password = "sample+token" };
        MediaItem Movie(string key) => new() { Key = key, Title = "Film " + key, SourceId = source.Id };
        var first = Movie("41");
        var second = Movie("42");
        var unrelated = Movie("46");
        unrelated.SourceId = "other";
        var known = Movie("47");
        known.ImdbRating = 76;
        var checkedAlready = Movie("48");
        checkedAlready.CheckedPlexRatings = true;
        var requests = 0;
        using var http = new HttpClient(new Handler(request =>
        {
            requests++;
            Check(request.RequestUri!.GetLeftPart(UriPartial.Path) == source.Url + "/library/metadata/41,42,43,44" &&
                request.Headers.GetValues("X-Plex-Token").Single() == source.Password,
                "Plex metadata request must be limited to missing ratings from the same server.");
            return Ok("""
                <MediaContainer>
                  <Video type="movie" ratingKey="42" title="Film 42" rating="9.1" ratingImage="imdb://image.rating"/>
                  <Video type="movie" ratingKey="41" title="Film 41" rating="8" ratingImage="imdb://image.rating.fake"/>
                  <Video type="movie" ratingKey="43" title="Wrong title" rating="9" ratingImage="imdb://image.rating"/>
                  <Directory type="show" ratingKey="44" title="Film 44" rating="9" ratingImage="imdb://image.rating"/>
                </MediaContainer>
                """);
        }));

        var scores = await Providers.PlexRatingsAsync(source,
            [first, second, Movie("43"), Movie("44"), Movie("45?secret"), unrelated, known, checkedAlready], default, http);

        Check(requests == 1 && scores.Count == 2 && scores[first] == 0 && scores[second] == 91,
            "Batched poster metadata assigned a missing, incorrect or unverified rating.");
    }

    private static async Task InvalidResponsesAsync()
    {
        var source = new Source { Kind = "M3U", Url = "https://list.example/?key=secret", GuideUrl = "https://guide.example/" };
        using var client = new HttpClient(new Handler(request => request.RequestUri!.Host == "list.example"
            ? Ok("#EXTM3U\n#EXTINF:-1 tvg-id=\"uk\",News\nhttps://video.example/live\n")
            : Ok("""<!DOCTYPE tv [<!ENTITY secret SYSTEM "file:///forbidden">]><tv>&secret;</tv>""")));
        var library = await Providers.ImportAsync(source, null, default, client);
        Check(library.FailedSections.SequenceEqual(["guide"]) && library.Channels.Single().Shows.Count == 0
            && !library.Warnings.Single().Contains("secret"), "Unsafe guide was imported or exposed provider details.");

        int redirects = 0;
        using var refused = new HttpClient(new Handler(_ =>
        {
            redirects++;
            return new HttpResponseMessage(HttpStatusCode.Redirect) { Headers = { Location = new Uri("https://foreign.example") } };
        }));
        var plex = new Source { Kind = "Plex", Url = "https://plex.example", Password = "secret" };
        try
        {
            await Providers.ImportAsync(plex, null, default, refused);
            throw new InvalidOperationException("Plex redirects must be refused.");
        }
        catch (ProviderException error)
        {
            Check(redirects == 1 && !error.ToString().Contains("secret"), "Plex token might be disclosed.");
        }
        try
        {
            await Providers.ImportAsync(source, null, new CancellationToken(true), refused);
            throw new InvalidOperationException("Cancelled refresh continued.");
        }
        catch (OperationCanceledException)
        {
            Check(redirects == 1, "Cancelled refresh sent a request.");
        }
    }
}
