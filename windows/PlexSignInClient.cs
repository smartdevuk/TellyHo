using System.Net;
using System.Net.Http;
using System.Text.Json;
using System.Text.RegularExpressions;

namespace TellyHo;

internal sealed partial class PlexSignInClient(string clientId, HttpClient? client = null)
{
    private const string Plex = "https://plex.tv/api/v2";
    private const string Clients = "https://clients.plex.tv/api/v2";
    private const string Product = "Telly Ho!";
    private const string Invalid = "Plex returned incomplete sign-in details. Please sign in again.";
    internal const string Expired = "The Plex code expired. Start again for a new code.";
    private static readonly HttpClient SharedClient = new(new SocketsHttpHandler
    {
        AllowAutoRedirect = false,
        UseCookies = false,
        AutomaticDecompression = DecompressionMethods.GZip,
        PooledConnectionLifetime = TimeSpan.FromMinutes(5)
    })
    { MaxResponseContentBufferSize = 8 * 1024 * 1024 };

    internal sealed class Challenge(string id, string code, int seconds)
    {
        internal string Id { get; } = id;
        internal string Code { get; } = code;
        internal TimeSpan Lifetime { get; } = TimeSpan.FromSeconds(seconds);
    }

    internal sealed record Profile(string Id, string Uuid, string Name, bool Locked, string Role);

    internal sealed class Server(string id, string name, bool owned, string ownerId, bool home, string[] origins,
        string accessToken, Profile profile, string accountToken)
    {
        internal string Id { get; } = id;
        internal string Name { get; } = name;
        internal bool Owned { get; } = owned;
        internal string OwnerId { get; } = ownerId;
        internal bool Home { get; } = home;
        internal string[] Origins { get; } = origins;
        internal string AccessToken { get; } = accessToken;
        internal Profile Profile { get; } = profile;
        internal string AccountToken { get; } = accountToken;
    }

    private string approval = "";
    private List<Profile> profiles = [];
    private List<Server> servers = [];

    private static string Field(JsonElement row, string name) =>
        row.ValueKind == JsonValueKind.Object && row.TryGetProperty(name, out var value)
            && value.ValueKind is JsonValueKind.String or JsonValueKind.Number or JsonValueKind.True or JsonValueKind.False
            ? value.ToString().Trim() : "";
    private static string Credential(JsonElement row, string name) =>
        row.ValueKind == JsonValueKind.Object && row.TryGetProperty(name, out var value)
            && value.ValueKind == JsonValueKind.String ? value.GetString()! : "";
    private static bool? Flag(JsonElement row, string name) => Field(row, name).ToLowerInvariant() switch
    {
        "true" or "1" => true,
        "false" or "0" => false,
        _ => null
    };
    private static string DisplayName(JsonElement row, int limit, params string[] fields)
    {
        string name = fields.Select(key => Field(row, key).Trim()).FirstOrDefault(text => text != "") ?? "";
        return new string(name.Where(c => !char.IsControl(c)).Take(limit).ToArray());
    }
    private static bool IsKey(string value) => value.Length is > 0 and <= 100
        && value.All(c => char.IsAsciiLetterOrDigit(c) || c is '-' or '_');
    private static bool IsId(string value) => value.Length is > 0 and <= 19 && value[0] != '0' && value.All(char.IsAsciiDigit);
    private static bool IsToken(string value) => value.Length is > 0 and <= 8192 && value.All(c => c is >= '!' and <= '~');
    private static bool IsOrigin(string value) => value.Length < 280
        && Regex.IsMatch(value, @"\Ahttps://(?:[a-zA-Z0-9-]+\.)+plex\.direct(?::[0-9]{1,5})?\z")
        && Uri.TryCreate(value, UriKind.Absolute, out var uri) && uri.Port is > 0 and <= 65535;

    private HttpRequestMessage CreateRequest(string url, string? access, bool post = false)
    {
        if (!IsKey(clientId) || access != null && !IsToken(access)) throw new ProviderException(Invalid);
        var request = new HttpRequestMessage(post ? HttpMethod.Post : HttpMethod.Get, url);
        request.Headers.Add("X-Plex-Product", Product);
        request.Headers.Add("X-Plex-Client-Identifier", clientId);
        request.Headers.Add("X-Plex-Version", typeof(PlexSignInClient).Assembly.GetName().Version!.ToString(3));
        request.Headers.Add("X-Plex-Platform", "Windows");
        request.Headers.Add("X-Plex-Device", "Windows");
        if (access != null) request.Headers.Add("X-Plex-Token", access);
        return request;
    }

    private async Task<JsonElement> RequestAsync(string url, CancellationToken token, string? access = null,
        bool post = false, bool probe = false, bool unlocking = false, bool polling = false)
    {
        token.ThrowIfCancellationRequested();
        using var timeout = CancellationTokenSource.CreateLinkedTokenSource(token);
        timeout.CancelAfter(TimeSpan.FromSeconds(probe ? 4 : 20));
        using var request = CreateRequest(url, access, post);
        request.Headers.Add("Accept", "application/json");
        try
        {
            using var response = await (client ?? SharedClient).SendAsync(request, timeout.Token).ConfigureAwait(false);
            if (!response.IsSuccessStatusCode)
            {
                throw new ProviderException((int)response.StatusCode switch
                {
                    401 or 403 when unlocking => "Plex didn’t accept that PIN. Try again or choose another profile.",
                    401 or 403 or 498 => "Plex denied access. Please sign in again.",
                    404 when polling => Expired,
                    429 => "Plex is busy. Please wait a moment and try again.",
                    _ => "Plex couldn’t complete this step. Please try again."
                });
            }
            var bytes = await response.Content.ReadAsByteArrayAsync(timeout.Token).ConfigureAwait(false);
            return JsonSerializer.Deserialize<JsonElement>(bytes);
        }
        catch (JsonException) { throw new ProviderException(Invalid); }
        catch (Exception error) when (error is HttpRequestException or OperationCanceledException)
        {
            token.ThrowIfCancellationRequested();
            throw new ProviderException("Couldn’t reach Plex. Check your connection and try again.");
        }
    }

    internal async Task<Challenge> BeginAsync(bool manual, CancellationToken token)
    {
        approval = "";
        profiles = [];
        servers = [];
        string strong = manual ? "false" : "true";
        var result = await RequestAsync($"{Plex}/pins?strong={strong}", token, post: true).ConfigureAwait(false);
        string id = Field(result, "id"), code = Credential(result, "code");
        if (!IsId(id) || !IsKey(code)) throw new ProviderException(Invalid);
        int seconds = int.TryParse(Field(result, "expiresIn"), out int lifetime) ? lifetime : manual ? 300 : 900;
        return new Challenge(id, code, Math.Clamp(seconds, 1, 1800));
    }

    internal string BrowserUrl(Challenge challenge) =>
        $"https://app.plex.tv/auth#?clientID={Uri.EscapeDataString(clientId)}&code={Uri.EscapeDataString(challenge.Code)}"
        + "&context%5Bdevice%5D%5Bproduct%5D=" + Uri.EscapeDataString(Product);

    internal async Task<IReadOnlyList<Profile>?> PollAsync(Challenge challenge, CancellationToken token)
    {
        var result = await RequestAsync($"{Plex}/pins/{challenge.Id}", token, polling: true).ConfigureAwait(false);
        if (result.ValueKind != JsonValueKind.Object) throw new ProviderException(Invalid);
        if (!result.TryGetProperty("authToken", out var auth) || auth.ValueKind == JsonValueKind.Null
            || (auth.ValueKind == JsonValueKind.String && string.IsNullOrWhiteSpace(auth.GetString()))) return null;
        string access = Credential(result, "authToken");
        var account = await RequestAsync($"{Plex}/user", token, access).ConfigureAwait(false);
        string id = Field(account, "id");
        if (!IsId(id)) throw new ProviderException(Invalid);
        bool locked = Flag(account, "protected") == true;
        bool home = Flag(account, "home") != false || Flag(account, "restricted") == true
            || (int.TryParse(Field(account, "homeSize"), out int size) && size > 1);
        var viewers = new List<Profile>();
        if (!home && !locked)
        {
            string name = DisplayName(account, 60, "title", "username", "friendlyName");
            viewers.Add(new Profile(id, "", name == "" ? "My Plex account" : name, false, "Plex account"));
        }
        else
        {
            var data = await RequestAsync($"{Clients}/home/users", token, access).ConfigureAwait(false);
            if (data.ValueKind != JsonValueKind.Object || !data.TryGetProperty("users", out var users)
                || users.ValueKind != JsonValueKind.Array)
                throw new ProviderException(Invalid);
            foreach (var row in users.EnumerateArray())
            {
                if (Flag(row, "guest") == true && Flag(data, "guestEnabled") != true) continue;
                string profileId = Field(row, "id"), uuid = Field(row, "uuid");
                string name = DisplayName(row, 60, "title", "username", "friendlyName");
                if (!IsId(profileId) || !IsKey(uuid) || name == "") continue;
                bool requiresPin = Flag(row, "protected") == true || (profileId == id && locked);
                string role = Flag(row, "admin") == true ? "Home admin"
                    : Flag(row, "restricted") == true ? "Managed profile" : "Plex Home";
                viewers.Add(new Profile(profileId, uuid, name, requiresPin, role));
            }
        }
        if (viewers.Count == 0) throw new ProviderException("Plex didn’t return any Home profiles. Check your account and try again.");
        token.ThrowIfCancellationRequested();
        approval = access;
        profiles = viewers;
        return viewers;
    }

    internal async Task<IReadOnlyList<Server>> ServersAsync(Profile profile, string pin, CancellationToken token)
    {
        if (!profiles.Contains(profile)) throw new ProviderException(Invalid);
        servers = [];
        string access = approval;
        if (profile.Uuid != "")
        {
            if (profile.Locked && (pin.Length != 4 || !pin.All(char.IsAsciiDigit)))
                throw new ProviderException("Enter your four-digit Plex Home PIN.");
            string url = $"{Clients}/home/users/{profile.Uuid}/switch?includeSubscriptions=1";
            if (profile.Locked) url += "&pin=" + pin;
            var switched = await RequestAsync(url, token, approval, post: true, unlocking: profile.Locked).ConfigureAwait(false);
            access = Credential(switched, "authToken");
            var account = await RequestAsync($"{Plex}/user", token, access).ConfigureAwait(false);
            if (Field(account, "id") != profile.Id)
                throw new ProviderException("Plex returned a different profile. Please sign in again.");
        }

        return await DiscoverAsync(profile, access, token).ConfigureAwait(false);
    }

    private async Task<IReadOnlyList<Server>> DiscoverAsync(Profile profile, string access, CancellationToken token)
    {
        // Discover only the selected profile’s resources. Its account token never goes to a media server.
        var resources = await RequestAsync($"{Clients}/resources?includeHttps=1&includeRelay=1&includeIPv6=1",
            token, access).ConfigureAwait(false);
        if (resources.ValueKind != JsonValueKind.Array) throw new ProviderException(Invalid);
        var choices = new List<Server>();
        foreach (var row in resources.EnumerateArray())
        {
            if (!Field(row, "provides").Split(',', StringSplitOptions.TrimEntries).Contains("server")) continue;
            string id = Field(row, "clientIdentifier"), serverToken = Credential(row, "accessToken");
            if (!IsKey(id) || !IsToken(serverToken) || !row.TryGetProperty("connections", out var connections)
                || connections.ValueKind != JsonValueKind.Array) continue;
            var origins = connections.EnumerateArray()
                .OrderBy(item => Flag(item, "relay") == true ? 2 : Flag(item, "local") == true ? 0 : 1)
                .Select(item => Field(item, "uri").TrimEnd('/')).Where(IsOrigin).Distinct().Take(12).ToArray();
            if (origins.Length == 0) continue;
            string name = DisplayName(row, 80, "name");
            choices.Add(new Server(id, name == "" ? "Plex" : name, Flag(row, "owned") == true, Field(row, "ownerId"),
                Flag(row, "home") == true, origins, serverToken, profile, access));
        }
        if (choices.Count == 0)
            throw new ProviderException("No secure servers found. Check that this profile has access to a Plex server with secure connections.");
        token.ThrowIfCancellationRequested();
        servers = choices;
        return choices;
    }

    internal async Task<Source> ConnectAsync(Server server, CancellationToken token)
    {
        if (!servers.Contains(server)) throw new ProviderException(Invalid);
        foreach (string origin in server.Origins)
        {
            // Never offer a token to a stale address until the machine identity matches.
            if (!IsOrigin(origin)) continue;
            try
            {
                var data = await RequestAsync(origin + "/identity", token, probe: true).ConfigureAwait(false);
                if (data.ValueKind != JsonValueKind.Object || !data.TryGetProperty("MediaContainer", out var container)
                    || Field(container, "machineIdentifier") != server.Id) continue;
                return new Source
                {
                    Id = clientId,
                    Kind = "Plex",
                    Url = origin,
                    Name = server.Name,
                    Password = server.AccessToken,
                    PlexAccountToken = server.AccountToken,
                    PlexProfile = server.Profile.Name,
                    PlexProfileId = server.Profile.Id,
                    PlexServerId = server.Id
                };
            }
            catch (ProviderException) { continue; }
        }
        throw new ProviderException("Couldn’t verify this server. Check its secure connection and remote access, or choose another server.");
    }
}
