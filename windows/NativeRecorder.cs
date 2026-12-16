using System.IO;

namespace TellyHo;

public sealed partial class VideoSurface
{
    // One player per recording. The native reader, muxer and file writer are independent
    // of the playback surface. In particular, closing the preview must not close the file.
    internal sealed class NativeRecorder : IAsyncDisposable
    {
        private const string StartError = "Couldn’t start the recording. Check the channel and available storage.";
        private readonly TaskFactory worker = new(new ConcurrentExclusiveSchedulerPair(TaskScheduler.Default).ExclusiveScheduler);
        private readonly Vlc.EventCallback onEvent;
        private nint instance;
        private nint player;
        private bool disposed;
        private volatile bool failed;

        internal NativeRecorder()
        {
            onEvent = HandleEvent;
        }

        internal Task StartAsync(string url, string? userAgent, string file, CancellationToken token) =>
            worker.StartNew(() =>
            {
                ObjectDisposedException.ThrowIf(disposed, this);
                if (instance != 0) throw new InvalidOperationException("Recording already started.");
                token.ThrowIfCancellationRequested();
                if (!ProviderHttp.IsWebUrl(url))
                    throw new ProviderException("Choose a live channel with an HTTP or HTTPS address.");
                string agent = string.IsNullOrWhiteSpace(userAgent) ? "TellyHo/1.0 Windows" : userAgent.Trim();
                if (agent.Length > 256 || agent.Any(c => c is < ' ' or > '~'))
                    throw new ProviderException("The source user agent is invalid.");
                string destination = OutputPath(file);
                // A fragment is never part of an HTTP request. VLC would interpret it as an MRL selector.
                string address = new Uri(url).GetLeftPart(UriPartial.Query);
                try
                {
                    Start(address, agent, destination, token);
                    token.ThrowIfCancellationRequested();
                }
                catch (Exception error) when (error is TypeInitializationException or DllNotFoundException
                    or BadImageFormatException or EntryPointNotFoundException)
                {
                    throw new ProviderException(InstallError);
                }
                catch
                {
                    Release();
                    throw;
                }
            }, token);

        private static string OutputPath(string file)
        {
            if (!Path.IsPathFullyQualified(file) || !char.IsAsciiLetter(file[0]) || file[1] != ':'
                || file.AsSpan(2).Contains(':') || file.Any(char.IsControl) || file.Contains('"'))
                throw new ProviderException("Choose a local folder for recordings.");
            string path = Path.GetFullPath(file);
            if (!path.EndsWith(".ts.part", StringComparison.OrdinalIgnoreCase)
                || !Guid.TryParseExact(Path.GetFileName(path)[..^8], "N", out _)
                || !Directory.Exists(Path.GetDirectoryName(path)) || File.Exists(path) || Directory.Exists(path))
                throw new ProviderException("Couldn’t create a new file in the recordings folder.");
            // VLC chain values use backslashes for escapes. Double quotes are illegal in Windows paths.
            return path.Replace('\\', '/');
        }

        private void Start(string address, string agent, string destination, CancellationToken token)
        {
            instance = Vlc.Create(recording: true);
            if (instance == 0) throw new ProviderException(InstallError);
            token.ThrowIfCancellationRequested();
            nint media = Vlc.libvlc_media_new_location(instance, address);
            if (media == 0) throw new ProviderException(StartError);
            try
            {
                Vlc.libvlc_media_add_option(media, ":http-user-agent=" + agent);
                // Forward the original tracks to one transport stream, exclusively creating a
                // local file. No display, network output, transcoder or external process.
                Vlc.libvlc_media_add_option(media, ":sout-all");
                Vlc.libvlc_media_add_option(media,
                    ":sout=#standard{access=file{no-overwrite,no-format},mux=ts,dst=\"" + destination + "\"}");
                player = Vlc.libvlc_media_player_new_from_media(media);
            }
            finally
            {
                Vlc.libvlc_media_release(media);
            }
            if (player == 0) throw new ProviderException(StartError);
            var events = Vlc.libvlc_media_player_event_manager(player);
            if (events == 0 || Vlc.libvlc_event_attach(events, Vlc.Error, onEvent, 0) != 0)
                throw new ProviderException(StartError);
            token.ThrowIfCancellationRequested();
            if (Vlc.libvlc_media_player_play(player) != 0) throw new ProviderException(StartError);
        }

        private void HandleEvent(in Vlc.PlayerEvent notification, nint userData)
        {
            if (notification.Type == Vlc.Error) failed = true;
        }

        internal Task<PlaybackState> StateAsync() => worker.StartNew(() =>
        {
            if (disposed) return PlaybackState.Stopped;
            if (player == 0) return PlaybackState.Idle;
            var state = Vlc.libvlc_media_player_get_state(player);
            if (failed) return PlaybackState.Error;
            return state == PlaybackState.Idle ? PlaybackState.Opening : state;
        });

        // libVLC 3's stop can block until the input thread finishes and the muxer closes.
        // Only return control to the file promoter after the writer has released its handle.
        public ValueTask DisposeAsync() => new(worker.StartNew(Release));

        private void Release()
        {
            disposed = true;
            if (player != 0)
            {
                Vlc.libvlc_media_player_stop(player);
                Vlc.libvlc_media_player_release(player);
                player = 0;
                GC.KeepAlive(onEvent);
            }
            if (instance != 0)
            {
                Vlc.libvlc_release(instance);
                instance = 0;
            }
        }
    }
}
