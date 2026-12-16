using System.Net;
using System.Net.Http;
using System.Text.Json;

namespace TellyHo;

public static class PlexSignInTests
{
    public static void Run()
    {
        HomeProfileAsync().GetAwaiter().GetResult();
        StandaloneAndFailureAsync().GetAwaiter().GetResult();
    }

    private static void Check(bool condition, string message)
    {
        if (!condition) throw new InvalidOperationException(message);
    }

    private static HttpResponseMessage Ok(string data) => new(HttpStatusCode.OK) { Content = new StringContent(data) };

    private sealed class Handler(Func<HttpRequestMessage, string, HttpResponseMessage> respond) : HttpMessageHandler
    {
        protected override Task<HttpResponseMessage> SendAsync(HttpRequestMessage request, CancellationToken token)
        {
            var uri = request.RequestUri!;
            Check(uri.Scheme == "https" && !uri.AbsoluteUri.Contains("secret")
                && request.Headers.GetValues("X-Plex-Client-Identifier").Single() == "device",
                "Unexpected Plex client identity or credential in URL.");
            string credential = request.Headers.TryGetValues("X-Plex-Token", out var values) ? values.Single() : "";
            return Task.FromResult(respond(request, credential));
        }
    }

    private static async Task Refused(Func<Task> run, string expected)
    {
        try
        {
            await run();
            throw new InvalidOperationException("Unexpectedly linked a Plex provider.");
        }
        catch (ProviderException error)
        {
            Check(error.Message.Contains(expected, StringComparison.OrdinalIgnoreCase)
                && !error.ToString().Contains("secret") && !error.ToString().Contains("0012"),
                "Unexpected error or leaked credentials during Plex sign-in.");
        }
    }

    private static async Task HomeProfileAsync()
    {
        int polls = 0, switches = 0, probes = 0;
        using var http = new HttpClient(new Handler((request, access) =>
        {
            var uri = request.RequestUri!;
            switch (uri.Host, uri.AbsolutePath, access)
            {
                case ("plex.tv", "/api/v2/pins", ""):
                    Check(request.Method == HttpMethod.Post && uri.Query == "?strong=true", "Missing strong approval code.");
                    return Ok("""{"id":35,"code":"demo123","expiresIn":600}""");
                case ("plex.tv", "/api/v2/pins/35", ""):
                    return Ok(polls++ switch
                    {
                        0 => """{"authToken":null}""",
                        1 => """{"authToken":""}""",
                        _ => """{"authToken":"secret-approval"}"""
                    });
                case ("plex.tv", "/api/v2/user", "secret-approval"):
                    return Ok("""{"id":1,"title":"Pat","homeSize":3,"protected":true}""");
                case ("clients.plex.tv", "/api/v2/home/users", "secret-approval"):
                    return Ok("""
                        {"users":[{"id":1,"uuid":"owner","title":"Pat","admin":"1"},
                                  {"id":2,"uuid":"viewer-2","title":"Sam","protected":1,"restricted":true},
                                  {"id":3,"uuid":"guest","title":"Guest","guest":true},
                                  {"id":4,"uuid":"../bad","title":"Unexpected"}]}
                        """);
                case ("clients.plex.tv", "/api/v2/home/users/viewer-2/switch", "secret-approval"):
                    switches++;
                    Check(request.Method == HttpMethod.Post, "Profile switch must be a POST.");
                    return uri.Query switch
                    {
                        "?includeSubscriptions=1&pin=0012" => new(HttpStatusCode.Forbidden),
                        "?includeSubscriptions=1&pin=1234" => Ok("""{"authToken":"secret-other"}"""),
                        "?includeSubscriptions=1&pin=0099" => Ok("""{"authToken":"secret-viewer"}"""),
                        _ => throw new InvalidOperationException("Missing or malformed profile PIN.")
                    };
                case ("plex.tv", "/api/v2/user", "secret-other"):
                    return Ok("""{"id":1}""");
                case ("plex.tv", "/api/v2/user", "secret-viewer"):
                    return Ok("""{"id":2}""");
                case ("clients.plex.tv", "/api/v2/resources", "secret-viewer"):
                    return Ok("""
                        [{"provides":"player","clientIdentifier":"tablet","accessToken":"secret-tablet",
                          "connections":[{"uri":"https://tablet.plex.direct"}]},
                         {"provides":"server","clientIdentifier":"invalid","accessToken":"secret-invalid",
                          "connections":[{"uri":"http://insecure.plex.direct"},{"uri":"https://host.plex.direct.invalid"},
                            {"uri":"https://a.plex.direct:0"},{"uri":"https://a.plex.direct/path"},
                            {"uri":"https://a.plex.direct?query"},{"uri":"https://user@a.plex.direct"}]},
                         {"provides":"server","clientIdentifier":"films","name":"Family","accessToken":"secret-server",
                          "connections":[{"uri":"https://relay.plex.direct","relay":true},
                            {"uri":"https://remote.plex.direct:32400/"},
                            {"uri":"https://stale.plex.direct","local":true}]}]
                        """);
                case ("stale.plex.direct", "/identity", ""):
                    Check(++probes == 1, "Local Plex endpoint was not preferred.");
                    return Ok("""{"MediaContainer":{"machineIdentifier":"another-server"}}""");
                case ("remote.plex.direct", "/identity", ""):
                    Check(++probes == 2, "Remote Plex fallback failed.");
                    return Ok("""{"MediaContainer":{"machineIdentifier":"films"}}""");
                case ("remote.plex.direct", "/library/sections", "secret-server"):
                    return Ok("""<MediaContainer><Directory key="3" type="show" title="Sam’s TV"/></MediaContainer>""");
                case ("remote.plex.direct", "/library/sections/3/all", "secret-server"):
                    return Ok("""<MediaContainer><Directory type="show" ratingKey="50" title="A series"/></MediaContainer>""");
                default:
                    throw new InvalidOperationException("A Plex request was sent to the wrong host or used the wrong token.");
            }
        }));

        var client = new PlexSignInClient("device", http);
        var challenge = await client.BeginAsync(false, default);
        var browser = new Uri(client.BrowserUrl(challenge));
        Check(browser.Scheme == "https" && browser.Host == "app.plex.tv" && browser.AbsolutePath == "/auth"
            && browser.Query == "" && browser.Fragment.StartsWith("#?clientID=device&code=demo123&")
            && challenge.Lifetime == TimeSpan.FromMinutes(10), "Plex approval must use the official browser flow.");
        Check(await client.PollAsync(challenge, default) == null, "Pending approval was accepted.");
        Check(await client.PollAsync(challenge, default) == null, "Empty approval was accepted.");
        var profiles = (await client.PollAsync(challenge, default))!;
        Check(profiles.Count == 2 && profiles.All(profile => profile.Locked), "Plex Home guest or PIN rules failed.");
        var viewer = profiles.Single(profile => profile.Name == "Sam");
        await Refused(() => client.ServersAsync(viewer, "42", default), "four-digit");
        Check(switches == 0, "Sent an invalid PIN to Plex.");
        await Refused(() => client.ServersAsync(viewer, "0012", default), "PIN");
        await Refused(() => client.ServersAsync(viewer, "1234", default), "different profile");
        var server = (await client.ServersAsync(viewer, "0099", default)).Single();
        var source = await client.ConnectAsync(server, default);
        Check(source.Id == "device" && source.Kind == "Plex" && source.PlexProfile == "Sam" && source.PlexProfileId == "2"
            && source.PlexServerId == "films" && source.Name == "Family" && source.Url == "https://remote.plex.direct:32400"
            && source.Password == "secret-server" && source.PlexAccountToken == "secret-viewer" && source.Username == ""
            && !JsonSerializer.Serialize(source).Contains("secret-approval") && !JsonSerializer.Serialize(source).Contains("0099"),
            "Unexpected linked server, profile or persisted PIN.");
        var library = await Providers.ImportAsync(source, null, default, http);
        Check(library.Series.Single().Group == "Sam’s TV", "Selected Plex profile could not import its own library.");
    }

    private static async Task StandaloneAndFailureAsync()
    {
        bool expired = true, online = false;
        using var http = new HttpClient(new Handler((request, access) => (request.RequestUri!.PathAndQuery, access) switch
        {
            ("/api/v2/pins?strong=false", "") => Ok("""{"id":1,"code":"ABCD"}"""),
            ("/api/v2/pins/1", "") when expired => new(HttpStatusCode.NotFound),
            ("/api/v2/pins/1", "") => Ok("""{"authToken":"secret-account"}"""),
            ("/api/v2/user", "secret-account") => Ok("""{"id":17,"username":"Alex","home":false}"""),
            ("/api/v2/resources?includeHttps=1&includeRelay=1&includeIPv6=1", "secret-account") => Ok(online ? """
                [{"provides":"server","clientIdentifier":"home","name":"Home","accessToken":"secret-media",
                  "connections":[{"uri":"https://host.plex.direct"}]}]
                """ : "[]"),
            ("/identity", "") => new(HttpStatusCode.Redirect) { Headers = { Location = new Uri("https://example.invalid") } },
            _ => throw new InvalidOperationException("Unexpected standalone Plex request.")
        }));
        var client = new PlexSignInClient("device", http);
        var challenge = await client.BeginAsync(true, default);
        await Refused(() => client.PollAsync(challenge, default), "expired");
        expired = false;
        var profile = (await client.PollAsync(challenge, default))!.Single();
        Check(profile.Name == "Alex" && !profile.Locked, "Standalone profile failed.");
        await Refused(() => client.ServersAsync(profile, "", default), "No secure servers");
        online = true;
        var server = (await client.ServersAsync(profile, "", default)).Single();
        await Refused(() => client.ConnectAsync(server, default), "verify");
        try
        {
            await client.ConnectAsync(server, new CancellationToken(true));
            throw new InvalidOperationException("Cancelled Plex connection continued.");
        }
        catch (OperationCanceledException) { }
    }
}
