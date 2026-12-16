using System.Net;
using System.Net.Http;
using System.Text.Json;

namespace TellyHo;

public static class UpdateTests
{
    public static void Run()
    {
        WindowsOnlyAsync().GetAwaiter().GetResult();
        IncompleteChecksAsync().GetAwaiter().GetResult();
    }

    const string Repository = "https://github.com/example/telly/releases";
    const string FileName = "Telly-Ho-Windows-x64.msi";

    static object Release(string tag, bool draft = false, bool prerelease = false,
        string name = FileName, string? download = null) => new
    {
        draft, prerelease, tag_name = tag, html_url = $"{Repository}/tag/{tag}",
        assets = new[] { new { name, state = "uploaded", size = 42, browser_download_url = download ?? $"{Repository}/download/{tag}/{name}" } }
    };

    static HttpResponseMessage Releases(params object[] items) => new(HttpStatusCode.OK)
    {
        Content = new StringContent(JsonSerializer.Serialize(items))
    };

    sealed class Handler(Func<int, HttpResponseMessage> response) : HttpMessageHandler
    {
        int page;
        protected override Task<HttpResponseMessage> SendAsync(HttpRequestMessage request, CancellationToken token)
        {
            if (request.Method != HttpMethod.Get || request.Headers.Authorization != null || request.Headers.UserAgent.Count == 0 ||
                request.RequestUri!.AbsoluteUri != $"{WindowsUpdates.Feed}?per_page=50&page={++page}")
                throw new InvalidOperationException("Unexpected update request.");
            return Task.FromResult(response(page));
        }
    }

    static async Task WindowsOnlyAsync()
    {
        using var http = new HttpClient(new Handler(page =>
        {
            if (page == 2) return Releases(Release("windows-v7.10.2"), Release("windows-v7.6.0"));
            var first = Releases(
                Release("windows-v7.9.12"), Release("v9.0.0"), Release("mobile-v9.0.0"), Release("v9.0.0-firetv"),
                Release("windows-v9.0.0", prerelease: true), Release("windows-v8.8.0", draft: true),
                Release("windows-v9.1.0-rc"), Release("windows-v9.1.0.0"), Release("windows-v8.1"), Release("windows-v09.0.1"));
            first.Headers.Add("Link", "<https://example.invalid/unrelated>; rel=\"next\"");
            return first;
        }));
        var release = await WindowsUpdates.LatestAsync(default, http);
        if (release?.Version != new Version(7, 10, 2) ||
            release.Notes != $"{Repository}/tag/windows-v7.10.2" ||
            release.Installer != $"{Repository}/download/windows-v7.10.2/{FileName}")
            throw new InvalidOperationException("The highest stable Windows installer must win across all pages.");

        using var mobile = new HttpClient(new Handler(_ => Releases(Release("v7.8.0", name: "Telly-Ho.apk"))));
        if (await WindowsUpdates.LatestAsync(default, mobile) != null)
            throw new InvalidOperationException("Mobile releases do not update Windows.");
    }

    static async Task IncompleteChecksAsync()
    {
        static async Task Reject(Func<HttpResponseMessage> reply, string expected)
        {
            using var http = new HttpClient(new Handler(_ => reply()));
            try { await WindowsUpdates.LatestAsync(default, http); }
            catch (UpdateCheckException error) when (error.Message.Contains(expected)) { return; }
            throw new InvalidOperationException("An incomplete update check must not report success.");
        }

        await Reject(() => Releases(Release("windows-v7.8.0"), Release("windows-v7.8.2", name: "Telly-Ho.apk")), "installer");
        await Reject(() => Releases(Release("windows-v7.8.2", download: "https://example.invalid/setup.msi")), "installer");
        await Reject(() => new(HttpStatusCode.TooManyRequests), "limiting");
        await Reject(() => new(HttpStatusCode.OK) { Content = new StringContent("{") }, "incomplete");
        await Reject(() => throw new HttpRequestException(), "connection");
        await Reject(() => throw new TaskCanceledException(), "too long");
        try
        {
            using var http = new HttpClient(new Handler(_ => throw new InvalidOperationException("Cancelled request was sent.")));
            await WindowsUpdates.LatestAsync(new CancellationToken(true), http);
            throw new InvalidOperationException("Cancelled update check reported success.");
        }
        catch (OperationCanceledException) { }
    }
}
