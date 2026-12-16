using System.Net;
using System.Net.Http;
using System.Text.Json;
using System.Text.RegularExpressions;

namespace TellyHo;

internal static class PlexOffline
{
    internal static Task<(HttpResponseMessage Response, string SectionId)> OpenAsync(Source source, MediaItem item, HttpClient client, CancellationToken token) =>
        new PlexSignInClient(source.Id, client).OpenDownloadAsync(source, item, token);
}

internal sealed partial class PlexSignInClient
{
    private const string Reconnect = "Sign in to Plex again and choose the profile that added this title.";
    private const string Changed = "This Plex title or file has changed. Refresh Plex and select the title again.";
    private const string PassRequired = "Plex couldn’t confirm Downloads for this profile. Check its Plex Pass or choose an eligible Home profile.";
    private const string Permission = "This profile can’t download from this library. Ask the server owner to enable Allow Downloads in Plex.";

    private static JsonElement Property(JsonElement row, string name) =>
        row.ValueKind == JsonValueKind.Object && row.TryGetProperty(name, out var value) ? value : default;

    private static IEnumerable<JsonElement> Rows(JsonElement row, string name) =>
        Property(row, name) is { ValueKind: JsonValueKind.Array } values ? values.EnumerateArray() : Array.Empty<JsonElement>();

    private static JsonElement Only(IEnumerable<JsonElement> rows)
    {
        var matches = rows.Take(2).ToArray();
        return matches.Length == 1 ? matches[0] : default;
    }

    // Missing permissions may require a second check. Never treat an explicit denial as missing.
    private static bool? Allows(JsonElement row, string name = "allowSync") =>
        Property(row, name).ValueKind is JsonValueKind.Undefined or JsonValueKind.Null ? null : Flag(row, name) == true;

    private static bool HasPass(JsonElement row, string field) => Rows(row, field).Any(entry =>
        (entry.ValueKind == JsonValueKind.String ? entry.ToString().Trim() : Field(entry, "id")).ToLowerInvariant()
            is "pass" or "plexpass" or "plex_pass" or "downloads" or "sync");

    internal async Task<(HttpResponseMessage Response, string SectionId)> OpenDownloadAsync(Source source, MediaItem item, CancellationToken token)
    {
        token.ThrowIfCancellationRequested();
        // Older sign-ins only saved the server token. Accept it only if Plex itself confirms
        // the same account and issues a fresh resource for the same machine.
        string access = source.PlexAccountToken == "" ? source.Password : source.PlexAccountToken;
        if (source.Kind != "Plex" || !IsId(source.PlexProfileId) || !IsKey(source.PlexServerId)
            || !IsOrigin(source.Url) || !IsToken(access)) throw new ProviderException(Reconnect);
        if (item.SourceId != source.Id || item.Kind is not ("film" or "episode") || !IsId(item.Key)
            || item.Id != $"{source.Id}:{item.Kind}:{item.Key}"
            || !Uri.TryCreate(item.Url, UriKind.Absolute, out var original) || original.Scheme != "https")
            throw new ProviderException(Changed);

        var account = await RequestAsync($"{Plex}/user?includeSubscriptions=1", token, access).ConfigureAwait(false);
        if (Field(account, "id") != source.PlexProfileId) throw new ProviderException(Reconnect);
        var profile = new Profile(source.PlexProfileId, "", source.PlexProfile, false, "");
        var resources = await DiscoverAsync(profile, access, token).ConfigureAwait(false);
        var matches = resources.Where(resource => resource.Id == source.PlexServerId).ToArray();
        if (matches.Length != 1)
            throw new ProviderException("This Plex server isn’t available to the selected profile. Check server sharing.");
        var server = matches[0];
        var session = await ConnectAsync(server, token).ConfigureAwait(false);

        async Task<JsonElement> ContainerAsync(string path) =>
            Property(await RequestAsync(session.Url + path, token, session.Password).ConfigureAwait(false), "MediaContainer");

        JsonElement capabilities = default;
        async Task<JsonElement> CapabilitiesAsync()
        {
            if (capabilities.ValueKind == JsonValueKind.Undefined)
            {
                capabilities = await ContainerAsync("/media/providers").ConfigureAwait(false);
                if (Field(capabilities, "machineIdentifier") != server.Id)
                    throw new ProviderException("Plex couldn’t verify this server. Refresh Plex and try again.");
            }
            return capabilities;
        }

        bool owner = await CheckAccountAsync(account, server, CapabilitiesAsync, token).ConfigureAwait(false);
        var metadata = await ContainerAsync("/library/metadata/" + item.Key).ConfigureAwait(false);
        var title = Only(Rows(metadata, "Metadata"));
        string section = Field(title, "librarySectionID"), collectionSection = Field(metadata, "librarySectionID");
        if (section == "") section = collectionSection;
        string name = Field(title, "title");
        if (!IsId(section) || collectionSection != "" && collectionSection != section
            || Field(title, "ratingKey") != item.Key || name == ""
            || name[..Math.Min(name.Length, 255)] != item.Title
            || Field(title, "type") != (item.Kind == "episode" ? "episode" : "movie"))
            throw new ProviderException(Changed);
        // A collection's flag describes the collection, not an individual item or directory.
        bool? allowed = Allows(title);
        if (allowed == false) throw new ProviderException("Plex disabled downloads for this title.");
        var libraries = await ContainerAsync("/library/sections").ConfigureAwait(false);
        var library = Only(Rows(libraries, "Directory").Where(row => Field(row, "key") == section));
        if (Field(library, "type") != (item.Kind == "episode" ? "show" : "movie"))
            throw new ProviderException(Changed);
        bool? libraryAllowed = Allows(library);
        if (libraryAllowed == false || (!owner && libraryAllowed == null
            && (allowed != true || Allows(await CapabilitiesAsync().ConfigureAwait(false)) != true)))
            throw new ProviderException(owner ? "Your Plex server disabled downloads for this library." : Permission);
        if (source.PlexDeniedDownloadSections.Contains(section))
            throw new ProviderException("Plex disabled downloads for this library. Refresh Plex if access has been restored.");

        // The cached URL is used only to match the file. Never request it or follow it as a fallback.
        var part = Only(Rows(title, "Media").Where(media => Allows(media) != false)
            .Select(media => Only(Rows(media, "Part"))).Where(row => Field(row, "key") == original.AbsolutePath));
        string path = Field(part, "key");
        var match = Regex.Match(path, @"\A/library/parts/([1-9][0-9]{0,18})(?:/[0-9]+)?/file\.[a-zA-Z0-9]{1,12}\z");
        if (!match.Success || Field(part, "id") is { Length: > 0 } id && id != match.Groups[1].Value
            || Allows(part) == false || Allows(part, "exists") == false || Allows(part, "accessible") == false)
            throw new ProviderException("Plex couldn’t provide this single file for download. Refresh Plex and check the source file.");
        long size = 0;
        if (Field(part, "size") is { Length: > 0 } bytes && (!long.TryParse(bytes, out size) || size <= 0))
            throw new ProviderException(Changed);
        return (await OpenOriginalAsync(session, path, size, owner, token).ConfigureAwait(false), section);
    }

    private async Task<bool> CheckAccountAsync(JsonElement account, Server server, Func<Task<JsonElement>> capabilities,
        CancellationToken token)
    {
        if (Flag(account, "restricted") == true)
        {
            var home = await RequestAsync($"{Clients}/home/users", token, server.AccountToken).ConfigureAwait(false);
            var users = Rows(home, "users");
            var member = Only(users.Where(row => Field(row, "id") == server.Profile.Id));
            var admin = Only(users.Where(row => Flag(row, "admin") == true));
            string adminId = Field(admin, "id");
            if (Flag(member, "restricted") != true || Flag(member, "admin") == true
                || Flag(member, "guest") == true && Flag(home, "guestEnabled") != true
                || !IsId(adminId) || adminId == server.Profile.Id || Flag(admin, "restricted") == true
                || server.Owned || (server.OwnerId == "" ? !server.Home : server.OwnerId != adminId))
                throw new ProviderException("Plex couldn’t verify this managed profile’s Home server. Check the profile and server.");
            bool eligible = Allows(home, "subscription")
                ?? (server.OwnerId == adminId && Flag(await capabilities().ConfigureAwait(false), "myPlexSubscription") == true);
            if (!eligible) throw new ProviderException(PassRequired);
            return false;
        }

        bool owner = server.Owned && (server.OwnerId == "" || server.OwnerId == server.Profile.Id);
        var subscription = Property(account, "subscription");
        string plan = Field(subscription, "plan").ToLowerInvariant();
        bool? active = Allows(subscription, "active"), subscriptionActive = Allows(account, "subscriptionActive");
        if (active == false || subscriptionActive == false || plan.Contains("remote"))
            throw new ProviderException(PassRequired);
        if (HasPass(account, "roles") || ((active ?? subscriptionActive) == true
            && (HasPass(subscription, "features") || plan is "lifetime" or "plexpass" or "plex_pass")))
            return owner;
        // A server can attest to its owner's subscription, never an independent viewer's.
        if (!owner || Flag(await capabilities().ConfigureAwait(false), "myPlexSubscription") != true)
            throw new ProviderException(PassRequired);
        return true;
    }

    private async Task<HttpResponseMessage> OpenOriginalAsync(Source session, string path, long size, bool owner, CancellationToken token)
    {
        using var request = CreateRequest(session.Url + path + "?download=1", session.Password);
        request.Headers.Add("Accept-Encoding", "identity");
        var response = await (client ?? SharedClient).SendAsync(request, HttpCompletionOption.ResponseHeadersRead, token)
            .ConfigureAwait(false);
        try
        {
            if (response.StatusCode != HttpStatusCode.OK)
                throw new ProviderException((int)response.StatusCode switch
                {
                    401 or 498 => Reconnect,
                    403 when owner => "Plex refused this download. Check Downloads access and the original file on your server.",
                    403 => Permission,
                    404 => Changed,
                    _ => "Plex couldn’t supply the original video for download. Try another version."
                });
            var headers = response.Content.Headers;
            if (headers.ContentRange != null || (headers.ContentLength ?? size) <= 0
                || size > 0 && headers.ContentLength is long length && length != size)
                throw new ProviderException("Plex didn’t supply the complete original file. Refresh Plex and try again.");
            if (headers.ContentLength == null && size > 0) headers.ContentLength = size;
            return response;
        }
        catch
        {
            response.Dispose();
            throw;
        }
    }
}
