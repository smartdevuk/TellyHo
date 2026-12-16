using System.Net;
using System.Net.Http;
using System.Text.Json;
using System.Text.RegularExpressions;

namespace TellyHo;

internal sealed class UpdateCheckException(string message) : Exception(message) { }

internal static class WindowsUpdates
{
    internal sealed record Release(Version Version, string Notes, string Installer);
    internal const string InstallerName = "Telly-Ho-Windows-x64.msi";
    internal const string Feed = "https://api.github.com/repositories/1497913117/releases";
    internal static readonly Version Installed = new(typeof(WindowsUpdates).Assembly.GetName().Version!.ToString(3));
    const string Missing = "The Windows installer isn’t available yet. Please try again later.";
    const string Invalid = "GitHub returned incomplete Windows release details. Please try again later.";

    private static readonly HttpClient GitHub = new(new SocketsHttpHandler
    {
        AllowAutoRedirect = false,
        UseCookies = false,
        AutomaticDecompression = DecompressionMethods.GZip,
        PooledConnectionLifetime = TimeSpan.FromMinutes(5)
    }) { MaxResponseContentBufferSize = 8 * 1024 * 1024 };

    // Mobile owns /latest. Inspect the stable Windows tags independently, including older pages.
    internal static async Task<Release?> LatestAsync(CancellationToken token, HttpClient? client = null)
    {
        using var deadline = CancellationTokenSource.CreateLinkedTokenSource(token);
        deadline.CancelAfter(TimeSpan.FromSeconds(20));
        try
        {
            Version? newest = null;
            Release? result = null;
            for (int page = 1; page <= 20; page++)
            {
                token.ThrowIfCancellationRequested();
                using var request = new HttpRequestMessage(HttpMethod.Get, $"{Feed}?per_page=50&page={page}");
                request.Headers.UserAgent.ParseAdd($"TellyHo-Windows/{Installed}");
                request.Headers.Add("Accept", "application/vnd.github+json");
                request.Headers.Add("X-GitHub-Api-Version", "2022-11-28");
                request.Headers.CacheControl = new() { NoCache = true };
                using var response = await (client ?? GitHub).SendAsync(request, deadline.Token).ConfigureAwait(false);
                if (response.StatusCode is HttpStatusCode.Forbidden or HttpStatusCode.TooManyRequests)
                    throw new UpdateCheckException("GitHub is limiting update checks. Please try again later.");
                if (response.StatusCode != HttpStatusCode.OK)
                    throw new UpdateCheckException($"GitHub couldn’t check for updates (HTTP {(int)response.StatusCode}). Try again later.");

                var bytes = await response.Content.ReadAsByteArrayAsync(deadline.Token).ConfigureAwait(false);
                using var data = JsonDocument.Parse(bytes);
                if (data.RootElement.ValueKind != JsonValueKind.Array) throw new UpdateCheckException(Invalid);
                foreach (var release in data.RootElement.EnumerateArray())
                {
                    if (!IsFalse(release, "draft") || !IsFalse(release, "prerelease")) continue;
                    string tag = Field(release, "tag_name");
                    const string prefix = "windows-v";
                    if (!tag.StartsWith(prefix, StringComparison.Ordinal) ||
                        !Version.TryParse(tag.AsSpan(prefix.Length), out var version) ||
                        version.Build < 0 || version.Revision >= 0 || tag != prefix + version ||
                        (newest != null && version <= newest)) continue;
                    newest = version;
                    result = ReadRelease(release, tag, version);
                }
                // Never send requests to URLs supplied in Link headers.
                if (response.Headers.TryGetValues("Link", out var links) && links.Any(l => l.Contains("rel=\"next\"")))
                    continue;
                if (newest != null && result == null) throw new UpdateCheckException(Missing);
                return result;
            }
            throw new UpdateCheckException("The GitHub release history was too long to check.");
        }
        catch (JsonException) { throw new UpdateCheckException(Invalid); }
        catch (OperationCanceledException) when (!token.IsCancellationRequested)
        {
            throw new UpdateCheckException("GitHub took too long to respond. Please try again.");
        }
        catch (HttpRequestException)
        {
            throw new UpdateCheckException("Couldn’t reach GitHub. Check your connection and try again.");
        }
    }

    private static bool IsFalse(JsonElement item, string key) => item.ValueKind == JsonValueKind.Object
        && item.TryGetProperty(key, out var value) && value.ValueKind == JsonValueKind.False;

    private static string Field(JsonElement item, string key) => item.ValueKind == JsonValueKind.Object
        && item.TryGetProperty(key, out var value) && value.ValueKind == JsonValueKind.String ? value.GetString()! : "";

    private static Release? ReadRelease(JsonElement release, string tag, Version version)
    {
        // Only open canonical HTTPS links for this exact tag, in the same repository as its release.
        string notes = Field(release, "html_url");
        var match = Regex.Match(notes, @"\A(https://github\.com/[A-Za-z0-9-]{1,39}/[A-Za-z0-9_-][A-Za-z0-9._-]{0,99}/releases)/tag/([a-z0-9.-]+)\z");
        if (!match.Success || match.Groups[2].Value != tag ||
            !release.TryGetProperty("assets", out var assets) || assets.ValueKind != JsonValueKind.Array) return null;
        string installer = $"{match.Groups[1].Value}/download/{tag}/{InstallerName}";
        foreach (var asset in assets.EnumerateArray())
        {
            if (Field(asset, "name") == InstallerName && Field(asset, "state") == "uploaded"
                && Field(asset, "browser_download_url") == installer
                && asset.TryGetProperty("size", out var size) && size.ValueKind == JsonValueKind.Number
                && size.TryGetInt64(out long bytes) && bytes > 0)
                return new Release(version, notes, installer);
        }
        return null;
    }
}
