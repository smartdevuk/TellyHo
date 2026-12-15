package app.tellyho.player

import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.media3.common.C
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.net.ServerSocket
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = TellyHoApplication::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class OfflinePlaybackTest {
    @get:Rule val compose = createAndroidComposeRule<MainActivity>()
    private lateinit var offline: OfflineDownloads
    private lateinit var saved: OfflineItem
    private val id = "b".repeat(64)

    @Before fun saveLocalProgrammeWithoutAProvider() {
        val context = compose.activity.application as TellyHoApplication
        offline = context.offline
        runBlocking { offline.awaitInitialized() }
        val file = offline.file(id, "ts")
        javaClass.getResourceAsStream("/offline-sample.ts")!!.use { input -> file.outputStream().use { output -> input.copyTo(output) } }
        saved = OfflineItem(id, "removed-provider", "42", "channel.test", "Saved channel", "Offline test programme",
            10_000, 13_000, archiveOffset = -500, status = OfflineStatus.Ready, bytes = file.length(), totalBytes = file.length(), position = 1000)
        val secrets = object : Secrets {
            override fun encrypt(value: String) = "test-cipher"
            override fun decrypt(value: String): String = error("Offline playback must not decrypt a provider URL")
        }
        OfflineStore(context, secrets).use { it.save(saved, "https://invalid.example/never-open") }
        assertNull(context.repository.store.source(saved.sourceId))
    }

    @After fun closeOfflineCoordinator() { runBlocking { offline.closeAndJoin() } }

    @Test fun subtitlesStartOffForEachDownloadAndThePreviousStreamingChoiceIsRestored() {
        val playback = compose.activity.playback
        val player = playback.player
        compose.runOnIdle {
            player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
                .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false).build()
            playback.playOffline(saved)
            assertTrue(C.TRACK_TYPE_TEXT in player.trackSelectionParameters.disabledTrackTypes)
            player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
                .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false).build()
            assertFalse(C.TRACK_TYPE_TEXT in player.trackSelectionParameters.disabledTrackTypes)
            playback.playOffline(saved)
            assertTrue(C.TRACK_TYPE_TEXT in player.trackSelectionParameters.disabledTrackTypes)
            playback.stop()
            assertFalse(C.TRACK_TYPE_TEXT in player.trackSelectionParameters.disabledTrackTypes)
        }
    }

    @Test fun savedProgrammeResumesAndSeeksThroughALocalSourceWithoutTheProvider() {
        val playback = compose.activity.playback

        compose.runOnIdle { playback.playOffline(saved) }
        compose.waitUntil(10_000) { compose.waitForIdle(); playback.player.currentMediaItem?.mediaId == "offline:$id" }

        compose.runOnIdle {
            val media = playback.player.currentMediaItem!!
            assertEquals("file", media.localConfiguration!!.uri.scheme)
            assertEquals(500, media.clippingConfiguration.startPositionMs)
            assertEquals(3500, media.clippingConfiguration.endPositionMs)
            assertEquals(id, playback.state.value.playing?.offlineId)
            assertFalse(offline.state.value.streaming)
            playback.player.pause()
            playback.seek(2000)
            assertEquals(2000, playback.player.currentPosition)
            assertEquals(media.localConfiguration!!.uri, playback.player.currentMediaItem!!.localConfiguration!!.uri)
            playback.saveProgress()
        }
        compose.waitUntil(10_000) { offline.item(id)?.position == 2000L }
        assertEquals(OfflineStatus.Ready, offline.item(id)?.status)
    }

    @Test fun openingAFilmWithASavedCopyUsesItsLocalFileWithoutCatchupClipping() {
        val film = Channel("movie", "removed-provider", "42", "movie", "Offline test programme", duration = 3000)
        val fileId = offlineId(film)
        val local = saved.copy(id = fileId, mediaId = film.id, mediaType = film.type)
        offline.file(id, "ts").copyTo(offline.file(fileId, "video"), overwrite = true)
        OfflineStore(compose.activity, TestSecrets()).use { it.save(local, "https://invalid.example/never-open") }
        offline.startDownloads()
        compose.waitUntil(10_000) { offline.item(fileId)?.status == OfflineStatus.Ready }
        val playback = compose.activity.playback
        compose.runOnIdle { playback.play(film) }
        compose.waitUntil(10_000) { compose.waitForIdle(); playback.player.currentMediaItem?.mediaId == "offline:$fileId" }
        compose.runOnIdle {
            assertTrue(C.TRACK_TYPE_TEXT in playback.player.trackSelectionParameters.disabledTrackTypes)
            val media = playback.player.currentMediaItem!!
            assertEquals("file", media.localConfiguration!!.uri.scheme)
            assertEquals(0L, media.clippingConfiguration.startPositionMs)
            assertEquals(androidx.media3.common.C.TIME_END_OF_SOURCE, media.clippingConfiguration.endPositionMs)
            assertEquals(1000L, playback.player.currentPosition)
            assertNull(playback.state.value.playing?.programme)
            assertFalse(offline.state.value.streaming)
        }
    }

    @Test fun missingLocalFileShowsAnErrorWithoutTryingTheProvider() {
        offline.file(id, "ts").delete()
        val playback = compose.activity.playback

        compose.runOnIdle { playback.playOffline(saved) }
        compose.waitUntil(10_000) { compose.waitForIdle(); playback.state.value.error.isNotBlank() }

        compose.runOnIdle {
            assertEquals("This saved copy is unavailable. Open Offline and download it again.", playback.state.value.error)
            assertEquals(0, playback.player.mediaItemCount)
            assertFalse(offline.state.value.streaming)
        }
        assertEquals(OfflineStatus.Failed, offline.item(id)?.status)
    }

    @Test fun streamingStillOpensAfterLocalPlaybackAndAfterChangingChannels() {
        val context = compose.activity
        val secrets = TestSecrets()
        val library = LibraryStore(context, secrets, "offline-playback-streaming.db")
        val onlinePlayer = Playback(context, LibraryRepository(context, secrets, library))
        val requests = AtomicInteger()
        val sample = javaClass.getResourceAsStream("/offline-sample.ts")!!.use { it.readBytes() }
        ServerSocket(0).use { server ->
            server.soTimeout = 10_000
            val responses = FutureTask<Unit> {
                while (requests.get() < 2) {
                    server.accept().use { socket ->
                        socket.soTimeout = 5000
                        val reader = socket.getInputStream().bufferedReader()
                        val request = reader.readLine().orEmpty()
                        while (!reader.readLine().isNullOrEmpty()) { }
                        socket.getOutputStream().apply {
                            write("HTTP/1.1 200 OK\r\nContent-Type: video/mp2t\r\nContent-Length: ${sample.size}\r\nConnection: close\r\n\r\n".toByteArray())
                            write(sample); flush()
                        }
                        requests.set(if (request.startsWith("GET /second.ts ")) 2 else 1)
                    }
                }
            }
            thread(isDaemon = true, name = "local-playback-fixture") { responses.run() }
            val address = "http://127.0.0.1:${server.localPort}/sample.ts"
            library.saveSource("local-http", "Local test server", "m3u", Connection(address))
            val channel = Channel("local-channel", "local-http", "42", name = "Local fixture", streamCipher = secrets.encrypt(address))
            try {
                compose.runOnIdle { onlinePlayer.playOffline(saved) }
                compose.waitUntil(10_000) { compose.waitForIdle(); onlinePlayer.player.currentMediaItem?.localConfiguration?.uri?.scheme == "file" }
                compose.runOnIdle { onlinePlayer.play(channel) }
                compose.waitUntil(10_000) { compose.waitForIdle(); requests.get() >= 1 }
                compose.runOnIdle { onlinePlayer.play(channel.copy(id = "second-local-channel", streamCipher = secrets.encrypt(address.replace("sample.ts", "second.ts")))) }
                compose.waitUntil(10_000) { compose.waitForIdle(); requests.get() == 2 }
                responses.get(5, TimeUnit.SECONDS)
                assertTrue(offline.state.value.streaming)
            } finally {
                compose.runOnIdle { onlinePlayer.release() }
                library.close()
            }
        }
    }
}
