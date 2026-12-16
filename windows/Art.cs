using System.IO;
using System.Net.Http;
using System.Windows;
using System.Windows.Controls;
using System.Windows.Media;
using System.Windows.Media.Imaging;

namespace TellyHo;

public static class Art
{
    private static readonly HttpClient Client = new(new SocketsHttpHandler { MaxConnectionsPerServer = 6, UseCookies = false })
    { Timeout = TimeSpan.FromSeconds(10) };
    private static readonly Dictionary<string, BitmapSource?> Images = [];
    private static long cacheBytes;
    private static long Cost(BitmapSource? image) => image==null ? 0 : (long)image.PixelWidth*image.PixelHeight*4;
    private static readonly Dictionary<string, HashSet<Action>> Pending = [];
    private static readonly SemaphoreSlim Slots = new(6);
    private static readonly Dictionary<string, BitmapImage> Originals = [];
    public static BitmapImage Local(string name)
    {
        if (Originals.TryGetValue(name, out var loaded)) return loaded;
        var result = new BitmapImage(new Uri($"pack://application:,,,/Assets/{name}.png"));
        result.Freeze();
        return Originals[name] = result;
    }
    public static ImageSource? Get(string uri, int decodeWidth, Action? invalidate = null)
    {
        if (string.IsNullOrWhiteSpace(uri)) return null;
        if (App.Smoke && uri.StartsWith("art:") && uri[4..] is "preview" or "series" or "home" or "offline" or "guide" or "films")
            return Local(uri[4..]);
        if (!ProviderHttp.IsWebUrl(uri)) return null;
        string key = decodeWidth + "|" + uri;
        if (Images.TryGetValue(key, out var ready)) return ready;
        if (!Pending.TryGetValue(key, out var listeners))
        {
            if (Pending.Count > 140) return null;
            Pending[key] = listeners = [];
            _ = Fetch(key, uri, decodeWidth);
        }
        if (invalidate != null) listeners.Add(invalidate);
        return null;
    }
    private static async Task Fetch(string key, string uri, int width)
    {
        BitmapSource? result = null;
        await Task.Yield();
        await Slots.WaitAsync();
        try
        {
            result = await Task.Run(async () =>
            {
                using var request = new HttpRequestMessage(HttpMethod.Get, uri);
                request.Headers.UserAgent.ParseAdd("TellyHo/7.8");
                using var response = await Client.SendAsync(request, HttpCompletionOption.ResponseHeadersRead);
                response.EnsureSuccessStatusCode();
                using var timeout = new CancellationTokenSource(TimeSpan.FromSeconds(10));
                await response.Content.LoadIntoBufferAsync(6_000_000, timeout.Token);
                using var stream = await response.Content.ReadAsStreamAsync();
                var b = new BitmapImage();
                b.BeginInit();
                b.StreamSource = stream;
                b.CacheOption = BitmapCacheOption.OnLoad;
                b.DecodePixelWidth = width;
                b.EndInit();
                b.Freeze();
                return b;
            });
        }
        catch (Exception) { /* Broken provider logos use the local lettermark. */ }
        finally { Slots.Release(); }
        cacheBytes+=Cost(result);
        while (Images.Count > 0 && (Images.Count >= 620 || cacheBytes > 120L*1024*1024))
        {
            var oldest = Images.First();
            cacheBytes-=Cost(oldest.Value);
            Images.Remove(oldest.Key);
        }
        Images[key] = result;
        Pending.Remove(key, out var actions);
        if (result != null && actions != null) foreach (var action in actions) action();
    }
    public static void Bind(Image image, string uri, int size)
    {
        image.Source = Get(uri, size, () => image.Source = Get(uri, size));
    }
    // Save only a small, re-encoded copy of an already loaded poster. No provider URLs
    // or image metadata need to be used when the library is opened offline.
    internal static void SaveCover(string uri, string file)
    {
        if (!Images.TryGetValue("420|" + uri, out var image) || image == null) return;
        try
        {
            double scale = Math.Min(120d / image.PixelWidth, 200d / image.PixelHeight);
            var small = new TransformedBitmap(image, new ScaleTransform(scale, scale));
            var encoder = new JpegBitmapEncoder { QualityLevel = 86 };
            encoder.Frames.Add(BitmapFrame.Create(small));
            using var output = File.Create(Path.ChangeExtension(file, ".jpg"));
            encoder.Save(output);
        }
        catch (Exception) { /* A missing cover never invalidates a completed video. */ }
    }
    internal static ImageSource? Cover(string file)
    {
        string path = Path.ChangeExtension(file, ".jpg");
        if (!File.Exists(path)) return null;
        try
        {
            using var input = File.OpenRead(path);
            var image = new BitmapImage();
            image.BeginInit();
            image.CacheOption = BitmapCacheOption.OnLoad;
            image.StreamSource = input;
            image.DecodePixelWidth = 104;
            image.EndInit();
            image.Freeze();
            return image;
        }
        catch (Exception) { return null; }
    }
}
