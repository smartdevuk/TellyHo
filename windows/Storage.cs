using System.IO;
using System.IO.Compression;
using System.Runtime.InteropServices;
using System.Security.Cryptography;
using System.Text.Json;

namespace TellyHo;

// Per-user Windows data protection, including the signed URLs in the programme cache.
internal static class Storage
{
    internal static string Root = Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData), "TellyHo", "Windows");
    internal static string Downloads => Path.Combine(Root, "Downloads");
    [StructLayout(LayoutKind.Sequential)]
    struct Blob { public int Size; public IntPtr Pointer; }
    [DllImport("crypt32.dll", SetLastError = true)]
    static extern bool CryptProtectData(ref Blob data, IntPtr description, IntPtr entropy, IntPtr reserved, IntPtr prompt, int flags, out Blob output);
    [DllImport("crypt32.dll", SetLastError = true)]
    static extern bool CryptUnprotectData(ref Blob data, IntPtr description, IntPtr entropy, IntPtr reserved, IntPtr prompt, int flags, out Blob output);
    [DllImport("kernel32.dll")]
    static extern IntPtr LocalFree(IntPtr handle);

    static byte[] Transform(byte[] bytes, bool protect)
    {
        var handle = GCHandle.Alloc(bytes, GCHandleType.Pinned);
        var input = new Blob { Size = bytes.Length, Pointer = handle.AddrOfPinnedObject() };
        Blob result = default;
        try
        {
            if (!(protect ? CryptProtectData(ref input, 0, 0, 0, 0, 1, out result) : CryptUnprotectData(ref input, 0, 0, 0, 0, 1, out result)))
                throw new CryptographicException();
            var buffer = new byte[result.Size];
            Marshal.Copy(result.Pointer, buffer, 0, buffer.Length);
            return buffer;
        }
        finally
        {
            handle.Free();
            if (result.Pointer != 0) LocalFree(result.Pointer);
        }
    }

    // Channel variants can share an entire schedule. Preserve shared references in the library cache.
    static readonly JsonSerializerOptions LibraryJson = new()
    {
        ReferenceHandler = System.Text.Json.Serialization.ReferenceHandler.Preserve
    };
    static string FileFor(string key) => Path.Combine(Root, key + ".bin");
    internal static void Save<T>(string key, T value)
    {
        Directory.CreateDirectory(Root);
        using var buffer = new MemoryStream();
        using (var zip = new GZipStream(buffer, CompressionLevel.Fastest, true)) JsonSerializer.Serialize(zip, value, typeof(T) == typeof(Library) ? LibraryJson : null);
        var path = FileFor(key);
        var temp = path + ".new";
        File.WriteAllBytes(temp, Transform(buffer.ToArray(), true));
        File.Move(temp, path, true);
    }
    internal static T Load<T>(string key) where T : new()
    {
        var file = FileFor(key);
        if (!File.Exists(file)) return new();
        using var buffer = new MemoryStream(Transform(File.ReadAllBytes(file), false));
        using var zip = new GZipStream(buffer, CompressionMode.Decompress);
        JsonSerializerOptions? options = typeof(T) == typeof(Library) ? LibraryJson : null;
        return JsonSerializer.Deserialize<T>(zip, options) ?? throw new InvalidDataException();
    }
    internal static void Remove(string key) => File.Delete(FileFor(key));
}
