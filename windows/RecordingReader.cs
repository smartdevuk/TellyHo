using System.IO;
using System.Runtime.InteropServices;
using Microsoft.Win32.SafeHandles;

namespace TellyHo;

public sealed partial class VideoSurface
{
    RecordingReader? recordingReader;
    int recordingDescriptor = -1;
    const string RecordingUnavailable = "Couldn’t open this recording. Check your recording folder and network connection.";

    static bool LocalDrivePath(string path) => path.Length >= 3 && char.IsAsciiLetter(path[0])
        && path[1] == ':' && Path.IsPathFullyQualified(path) && !path.AsSpan(2).Contains(':');

    // Only completed recordings can use a UNC path. Never pass it to a VLC URL parser
    // or SMB module. The file is opened as the signed-in Windows user on the player worker.
    nint OpenSavedRecording(string path, int request)
    {
        if (string.IsNullOrEmpty(path) || path.Any(char.IsControl)) return 0;
        path = path.Replace('/', '\\');
        bool share = path.StartsWith(@"\\", StringComparison.Ordinal) && path.Length > 2
            && path[2] is not ('?' or '.' or '\\') && !path.Contains(':')
            && Path.GetPathRoot(path) is { } root && root.AsSpan(2).Contains('\\');
        if ((!share && !LocalDrivePath(path)) || !Path.IsPathFullyQualified(path)
            || !string.Equals(path, Path.GetFullPath(path), StringComparison.OrdinalIgnoreCase)) return 0;
        var name = Path.GetFileNameWithoutExtension(path);
        if (!path.EndsWith(".ts", StringComparison.OrdinalIgnoreCase) || name.Length < 32
            || !Guid.TryParseExact(name.AsSpan(^32), "N", out _)) return 0;

        // VLC 3's callback input never advertises fast seeking, even with a seek callback.
        // Its TS demuxer needs that flag to probe the duration and seek by timestamp.
        using var file = File.OpenHandle(path, FileMode.Open, FileAccess.Read, FileShare.Read);
        if (request != generation) return 0;
        const int binary = 0x8000, noInherit = 0x80;
        recordingDescriptor = _open_osfhandle(file, binary | noInherit);
        if (recordingDescriptor < 0) return 0;
        file.SetHandleAsInvalid(); // Ownership transferred to the CRT until CloseSavedRecording.
        return libvlc_media_new_fd(instance, recordingDescriptor);
    }

    void CloseSavedRecording()
    {
        if (recordingDescriptor < 0) return;
        _close(recordingDescriptor);
        recordingDescriptor = -1;
    }

    // Use the same descriptor table as the bundled VideoLAN 3.0.24 x64 runtime.
    [DllImport("msvcrt.dll", CallingConvention = CallingConvention.Cdecl)]
    static extern int _open_osfhandle(SafeFileHandle handle, int flags);

    [DllImport("msvcrt.dll", CallingConvention = CallingConvention.Cdecl)]
    static extern int _close(int fd);

    [DllImport("TellyHo.LibVLC")]
    static extern nint libvlc_media_new_fd(nint instance, int fd);

    // Feed the player from the TS file being written. Only the recorder connects
    // to the provider, even when the viewer leaves the guide and comes back.
    nint OpenRecording(string path, int request)
    {
        recordingReader = new RecordingReader(path, () => request == generation);
        return libvlc_media_new_callbacks(instance, 0, recordingReader.Callback, 0, 0, 0);
    }

    [UnmanagedFunctionPointer(CallingConvention.Cdecl)]
    delegate nint ReadMedia(nint opaque, nint buffer, nuint length);

    [DllImport("TellyHo.LibVLC")]
    static extern nint libvlc_media_new_callbacks(nint instance, nint open, ReadMedia read, nint seek, nint close, nint opaque);

    sealed class RecordingReader : IDisposable
    {
        readonly string file;
        readonly Func<bool> current;
        readonly byte[] bytes = new byte[64 * 1024];
        internal readonly ReadMedia Callback;
        FileStream? input;
        volatile bool stopped;

        internal RecordingReader(string file, Func<bool> current)
        {
            this.file = file;
            this.current = current;
            Callback = Read;
        }

        nint Read(nint opaque, nint buffer, nuint length)
        {
            try
            {
                while (!stopped && current() && length > 0)
                {
                    if (input == null && File.Exists(file))
                    {
                        input = new FileStream(file, FileMode.Open, FileAccess.Read, FileShare.ReadWrite | FileShare.Delete);
                        // Start near the live edge at an MPEG-TS packet boundary.
                        input.Position = Math.Max(0, input.Length / 188 - 4096) * 188;
                    }
                    if (input != null)
                    {
                        int read = input.Read(bytes, 0, (int)Math.Min(length, (nuint)bytes.Length));
                        if (read > 0)
                        {
                            Marshal.Copy(bytes, 0, buffer, read);
                            return read;
                        }
                    }
                    // VLC uses zero for end-of-stream. Wait for the next packets,
                    // but release the callback promptly on stop or channel change.
                    Thread.Sleep(45);
                }
                return 0;
            }
            catch (Exception) { return -1; } // Never let exceptions cross the native boundary.
        }

        internal void Stop() => stopped = true;
        public void Dispose() => input?.Dispose();
    }
}
