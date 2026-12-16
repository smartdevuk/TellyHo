using System.IO;
using System.IO.Compression;
using System.Net;
using System.Net.Http;
using System.Text.Json;
using System.Xml;

namespace TellyHo;

internal sealed class ProviderException(string message) : Exception(message) { }

internal sealed class ProviderHttp
{
    private static readonly HttpClient SharedClient = new(new SocketsHttpHandler
    {
        AllowAutoRedirect = false,
        UseCookies = false,
        ConnectTimeout = TimeSpan.FromSeconds(15),
        PooledConnectionLifetime = TimeSpan.FromMinutes(5)
    })
    { Timeout = Timeout.InfiniteTimeSpan };

    private readonly HttpClient client;
    private readonly string userAgent;
    private readonly Source source;

    internal ProviderHttp(Source source, HttpClient? client)
    {
        this.source = source;
        this.client = client ?? SharedClient;
        userAgent = string.IsNullOrWhiteSpace(source.UserAgent) ? "TellyHo/1.0 Windows" : source.UserAgent.Trim();
        if (userAgent.Length > 256 || userAgent.Any(c => c is < ' ' or > '~'))
        {
            throw new ProviderException("Use a single line of up to 256 plain characters for the user agent.");
        }
    }

    internal static bool IsWebUrl(string value) =>
        Uri.TryCreate(value, UriKind.Absolute, out var uri) && uri.Scheme is "http" or "https"
        && uri.Host.Length != 0 && uri.UserInfo.Length == 0 && !value.Any(char.IsControl);

    internal async Task<T> ReadAsync<T>(string address, Func<Stream, CancellationToken, Task<T>> parse,
        CancellationToken token, int limit = 512 * 1024 * 1024)
    {
        if (!IsWebUrl(address))
        {
            throw new ProviderException("Enter a valid HTTP or HTTPS address.");
        }

        for (int attempt = 0; ; attempt++)
        {
            token.ThrowIfCancellationRequested();
            using var timeout = CancellationTokenSource.CreateLinkedTokenSource(token);
            timeout.CancelAfter(TimeSpan.FromMinutes(4));
            var delay = TimeSpan.FromMilliseconds(attempt == 0 ? 400 : 1200);
            try
            {
                using var response = await SendAsync(new Uri(address), timeout.Token).ConfigureAwait(false);
                if (response.StatusCode == HttpStatusCode.OK)
                {
                    if (response.Content.Headers.ContentLength > limit)
                    {
                        throw new ProviderException("The provider file exceeds the size limit.");
                    }
                    using var body = await response.Content.ReadAsStreamAsync(timeout.Token).ConfigureAwait(false);
                    var prefix = new byte[2];
                    await body.ReadExactlyAsync(prefix, timeout.Token).ConfigureAwait(false);
                    using var wire = new BoundedStream(body, timeout.Token, limit, prefix);
                    if (prefix[0] == 0x1f && prefix[1] == 0x8b)
                    {
                        using var gzip = new GZipStream(wire, CompressionMode.Decompress);
                        using var decoded = new BoundedStream(gzip, timeout.Token, limit);
                        return await parse(decoded, timeout.Token).ConfigureAwait(false);
                    }
                    return await parse(wire, timeout.Token).ConfigureAwait(false);
                }

                int status = (int)response.StatusCode;
                var retry = response.Headers.RetryAfter;
                var requested = retry?.Delta ?? (retry?.Date - DateTimeOffset.UtcNow) ?? TimeSpan.Zero;
                if (attempt == 2 || status is not (408 or 429 or >= 500 and <= 599) || requested > TimeSpan.FromSeconds(10))
                {
                    throw new ProviderException(status switch
                    {
                        401 or 403 => "The provider rejected access. Check your credentials and user agent.",
                        429 => "The provider is limiting requests. Try again later.",
                        _ => $"The provider returned HTTP {status}. Check the address and try again."
                    });
                }
                if (requested > delay)
                {
                    delay = requested;
                }
            }
            catch (Exception ex) when (ex is HttpRequestException or IOException or OperationCanceledException)
            {
                token.ThrowIfCancellationRequested();
                if (attempt == 2)
                {
                    throw new ProviderException("The provider connection failed or timed out. Check the address and network.");
                }
            }
            catch (Exception ex) when (ex is JsonException or XmlException or InvalidDataException or FormatException or ArgumentException)
            {
                token.ThrowIfCancellationRequested();
                throw new ProviderException("The provider returned invalid or incomplete data. Check the address and try again.");
            }
            await Task.Delay(delay, token).ConfigureAwait(false);
        }
    }

    private async Task<HttpResponseMessage> SendAsync(Uri location, CancellationToken token)
    {
        for (int hop = 0; ; hop++)
        {
            using var request = new HttpRequestMessage(HttpMethod.Get, location);
            request.Headers.TryAddWithoutValidation("User-Agent", userAgent);
            request.Headers.Add("Accept-Encoding", "gzip");
            if (source.Kind == "Plex")
            {
                request.Headers.Add("Accept", "application/xml");
                request.Headers.Add("X-Plex-Token", source.Password);
                request.Headers.Add("X-Plex-Product", "Telly Ho!");
                request.Headers.Add("X-Plex-Client-Identifier", source.Id);
            }
            var response = await client.SendAsync(request, HttpCompletionOption.ResponseHeadersRead, token).ConfigureAwait(false);
            if ((int)response.StatusCode is not (301 or 302 or 303 or 307 or 308))
            {
                return response;
            }
            using (response)
            {
                if (source.Kind == "Plex" || hop == 5 || response.Headers.Location is not { } redirect
                    || !Uri.TryCreate(location, redirect, out var next) || !IsWebUrl(next.AbsoluteUri)
                    || location.Scheme == "https" && next.Scheme != "https")
                {
                    throw new ProviderException("The provider redirect was refused. Use the final server address.");
                }
                location = next;
            }
        }
    }

    // XmlReader does not pass a cancellation token to ReadAsync. Apply it here, including during decompression.
    private sealed class BoundedStream(Stream inner, CancellationToken token, int remaining, byte[]? prefix = null) : Stream
    {
        private int position;
        public override bool CanRead => true;
        public override bool CanSeek => false;
        public override bool CanWrite => false;
        public override long Length => throw new NotSupportedException();
        public override long Position { get => throw new NotSupportedException(); set => throw new NotSupportedException(); }
        public override void Flush() { }
        public override long Seek(long offset, SeekOrigin origin) => throw new NotSupportedException();
        public override void SetLength(long value) => throw new NotSupportedException();
        public override void Write(byte[] buffer, int offset, int count) => throw new NotSupportedException();
        public override int Read(byte[] buffer, int offset, int count) =>
            ReadAsync(buffer, offset, count, token).GetAwaiter().GetResult();
        public override Task<int> ReadAsync(byte[] buffer, int offset, int count, CancellationToken cancellationToken) =>
            ReadAsync(buffer.AsMemory(offset, count), cancellationToken).AsTask();

        public override async ValueTask<int> ReadAsync(Memory<byte> buffer, CancellationToken cancellationToken = default)
        {
            token.ThrowIfCancellationRequested();
            int read;
            if (prefix != null && position < prefix.Length)
            {
                read = Math.Min(prefix.Length - position, buffer.Length);
                prefix.AsMemory(position, read).CopyTo(buffer);
                position += read;
            }
            else
            {
                read = await inner.ReadAsync(buffer, token).ConfigureAwait(false);
            }
            remaining -= read;
            if (remaining < 0)
            {
                throw new ProviderException("The provider file exceeds the size limit.");
            }
            return read;
        }
    }
}
