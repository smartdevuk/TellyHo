using System.Diagnostics;
using System.IO;
using System.Net;
using System.Net.Http;

namespace TellyHo;

public static class OfflineTransfer
{
    private const long MaximumBytes = 64L * 1024 * 1024 * 1024;
    private const long ReserveBytes = 256L * 1024 * 1024;
    private static readonly TimeSpan IdleTimeout = TimeSpan.FromSeconds(45);
    private static readonly HttpClient Client = new(new SocketsHttpHandler
    {
        AllowAutoRedirect = false,
        UseCookies = false,
        ConnectTimeout = TimeSpan.FromSeconds(15),
        PooledConnectionLifetime = TimeSpan.FromMinutes(5)
    })
    { Timeout = Timeout.InfiniteTimeSpan, MaxResponseContentBufferSize = 8 * 1024 * 1024 };

    public static Task<SavedVideo> SaveAsync(Source source, MediaItem item, IProgress<double> progress, CancellationToken token) =>
        Task.Run(() => SaveAsync(source, item, progress, token, Client, Storage.Downloads), token);

    internal static async Task<SavedVideo> SaveAsync(Source source, MediaItem item, IProgress<double> progress,
        CancellationToken token, HttpClient client, string folder)
    {
        token.ThrowIfCancellationRequested();
        if (source.Kind is not ("Xtream" or "M3U" or "Plex") || item.SourceId != source.Id
            || source.Kind == "Plex" && item.Kind is not ("film" or "episode")
            || item.Kind is not ("film" or "episode" or "catchup" or "archive") || !ProviderHttp.IsWebUrl(item.Url))
        {
            throw new ProviderException("Choose a film, episode or catch-up programme with a direct video link.");
        }

        string? partial = null;
        try
        {
            using var timeout = CancellationTokenSource.CreateLinkedTokenSource(token);
            timeout.CancelAfter(IdleTimeout);
            var ct = timeout.Token;
            var (download, sectionId) = source.Kind == "Plex"
                ? await PlexOffline.OpenAsync(source, item, client, ct)
                : (await OpenAsync(client, new Uri(item.Url), source.UserAgent, ct), "");
            using var response = download;
            var headers = response.Content.Headers;
            long? length = headers.ContentLength;
            string type = headers.ContentType?.MediaType?.ToLowerInvariant() ?? "";
            if (response.StatusCode != HttpStatusCode.OK || length == 0 || headers.ContentRange != null || type.StartsWith("text/", StringComparison.Ordinal)
                || type.Contains("html") || type.Contains("xml") || type.Contains("json") || type.Contains("mpegurl")
                || headers.ContentEncoding.Any(value => !value.Equals("identity", StringComparison.OrdinalIgnoreCase)))
            {
                throw InvalidVideo();
            }

            Directory.CreateDirectory(folder);
            var drive = new DriveInfo(Path.GetPathRoot(Path.GetFullPath(folder))!);
            CheckSpace(drive, 0, length);
            progress.Report(length.HasValue ? 0 : -1);
            using var input = await response.Content.ReadAsStreamAsync(ct);
            var buffer = new byte[128 * 1024];
            int count = await input.ReadAtLeastAsync(buffer, 1024, throwOnEndOfStream: false, ct);
            string extension = Extension(buffer.AsSpan(0, count));
            string name = Guid.NewGuid().ToString("N") + extension;
            string destination = Path.Combine(folder, name);
            long written = 0;
            long nextCheck = 0;
            var timer = Stopwatch.StartNew();
            await using (var output = new FileStream(destination + ".part", FileMode.CreateNew, FileAccess.Write,
                FileShare.None, bufferSize: 65536, FileOptions.Asynchronous | FileOptions.SequentialScan))
            {
                partial = destination + ".part";
                while (count > 0)
                {
                    ct.ThrowIfCancellationRequested();
                    written += count;
                    if (written > MaximumBytes || written > length)
                    {
                        throw new ProviderException("The video exceeds its expected size or the 64 GB download limit.");
                    }
                    if (written >= nextCheck)
                    {
                        CheckSpace(drive, written, length);
                        nextCheck = written + 8 * 1024 * 1024;
                    }
                    await output.WriteAsync(buffer.AsMemory(0, count), ct);
                    if (length is > 0 && written < length && timer.ElapsedMilliseconds >= 200)
                    {
                        progress.Report((double)written / length.Value);
                        timer.Restart();
                    }
                    timeout.CancelAfter(IdleTimeout);
                    count = await input.ReadAsync(buffer, ct);
                }
                if (length.HasValue && written != length || extension == ".ts" && written % 188 != 0)
                {
                    throw new ProviderException("The video ended early. Retry the download.");
                }
                await output.FlushAsync(ct);
            }

            ct.ThrowIfCancellationRequested();
            File.Move(partial, destination);
            partial = null;
            progress.Report(1);
            return new SavedVideo(new MediaItem
            {
                Id = item.Id,
                SourceId = item.SourceId,
                ParentId = item.ParentId,
                Kind = item.Kind,
                Title = item.Title,
                Group = item.Group,
                Year = item.Year,
                Description = item.Description,
                Rating = item.Rating,
                ImdbRating = item.ImdbRating,
                Added = item.Added,
                Season = item.Season,
                Episode = item.Episode
            }, name, DateTimeOffset.UtcNow)
            {
                Bytes = written,
                SourceName = source.Name,
                PlexProfileId = source.Kind == "Plex" ? source.PlexProfileId : "",
                PlexServerId = source.Kind == "Plex" ? source.PlexServerId : "",
                PlexSectionId = sectionId,
                PlexKey = source.Kind == "Plex" ? item.Key : ""
            };
        }
        catch (Exception ex) when (ex is HttpRequestException or IOException or UnauthorizedAccessException
            or OperationCanceledException or ArgumentException or FormatException or NotSupportedException)
        {
            token.ThrowIfCancellationRequested();
            throw new ProviderException("The download was interrupted. Check your connection and free storage, then retry.");
        }
        finally
        {
            if (partial != null)
            {
                try
                {
                    File.Delete(partial);
                }
                catch (Exception ex) when (ex is IOException or UnauthorizedAccessException)
                {
                    throw new ProviderException("Windows could not remove the unfinished download. Check your storage permissions.");
                }
            }
        }
    }

    private static void CheckSpace(DriveInfo drive, long written, long? length)
    {
        if (length > MaximumBytes)
        {
            throw new ProviderException("The video exceeds the 64 GB download limit.");
        }
        if (drive.AvailableFreeSpace < ReserveBytes + (length - written ?? 0))
        {
            throw new ProviderException("Free some storage before downloading this video.");
        }
    }

    private static async Task<HttpResponseMessage> OpenAsync(HttpClient client, Uri location, string userAgent, CancellationToken token)
    {
        if (userAgent.Length > 256 || userAgent.Any(c => c is < ' ' or > '~'))
        {
            throw new ProviderException("Check your provider user agent.");
        }
        for (int hop = 0; ; hop++)
        {
            using var request = new HttpRequestMessage(HttpMethod.Get, location);
            request.Headers.TryAddWithoutValidation("User-Agent", string.IsNullOrWhiteSpace(userAgent) ? "TellyHo/1.0 Windows" : userAgent);
            request.Headers.Add("Accept-Encoding", "identity");
            var response = await client.SendAsync(request, HttpCompletionOption.ResponseHeadersRead, token);
            if (response.StatusCode == HttpStatusCode.OK)
            {
                return response;
            }
            using (response)
            {
                if ((int)response.StatusCode is not (301 or 302 or 303 or 307 or 308))
                {
                    throw new ProviderException($"The provider could not supply a full video (HTTP {(int)response.StatusCode}).");
                }
                if (hop == 5 || response.Headers.Location is not { } redirect || !Uri.TryCreate(location, redirect, out var next)
                    || !ProviderHttp.IsWebUrl(next.AbsoluteUri) || location.Scheme == "https" && next.Scheme != "https")
                {
                    throw new ProviderException("The provider returned an unsafe or invalid download redirect.");
                }
                location = next;
            }
        }
    }

    private static ProviderException InvalidVideo() =>
        new("The provider did not return a direct video file. Playlists cannot be saved offline.");

    // Use the returned container signature, never a provider-controlled file name or extension.
    private static string Extension(ReadOnlySpan<byte> bytes)
    {
        if (bytes.Length < 1024) throw InvalidVideo();
        if (bytes[4..8].SequenceEqual("ftyp"u8) || bytes[4..8].SequenceEqual("moov"u8)) return ".mp4";
        if (bytes[..4] is [0x1a, 0x45, 0xdf, 0xa3]) return ".mkv";
        if (bytes.StartsWith("RIFF"u8) && bytes[8..12].SequenceEqual("AVI "u8)) return ".avi";
        if (bytes[..4] is [0, 0, 1, 0xba]) return ".mpg";
        if (bytes.StartsWith("FLV"u8)) return ".flv";
        if (bytes[0] == 0x47 && bytes[188] == 0x47 && bytes[376] == 0x47 && bytes[564] == 0x47 && bytes[752] == 0x47) return ".ts";
        throw InvalidVideo();
    }
}
