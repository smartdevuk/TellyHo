package app.tellyho.player

import android.app.Application
import android.content.Context
import android.net.Uri
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.TransferListener
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class OfflineDownloadsTest {
    private lateinit var context: Context
    private lateinit var library: LibraryStore
    private lateinit var repository: LibraryRepository
    private lateinit var downloads: OfflineDownloads
    private lateinit var directory: File
    private val tasks = CopyOnWriteArrayList<ControlledTransfer>()
    private var firstTransfer = CompletableDeferred<ControlledTransfer>()
    private val channel = Channel("channel", "tv", "42", name = "Family channel", epg = "family.tv", catchupDays = 7)
    private lateinit var programme: Programme
    private val idle = CompletableDeferred<Unit>()
    private val host = OfflineDownloadHost { idle.complete(Unit) }
    private var artworkHandler: (File, File, String) -> Boolean = { _, _, _ -> false }
    private val releaseArtwork = CountDownLatch(1)

    @Before fun setUp() = runBlocking {
        context = ApplicationProvider.getApplicationContext()
        context.deleteDatabase("offline-gate-library.db")
        context.deleteDatabase("offline-gate.db")
        directory = File(context.cacheDir, "offline-gate-${System.nanoTime()}")
        library = LibraryStore(context, TestSecrets(), "offline-gate-library.db")
        library.saveSource("tv", "Family TV", "xtream", Connection("https://provider.example", "user", "private-password"))
        library.clearStaging("tv"); library.stage(listOf(channel)); library.commitCatalogue("tv")
        val now = System.currentTimeMillis()
        programme = Programme("tv", channel.epg, "A finished programme", now - 3_600_000, now - 1_800_000)
        repository = LibraryRepository(context, TestSecrets(), library)
        downloads = OfflineDownloads(context, repository, OfflineStore(context, TestSecrets(), "offline-gate.db"), directory,
            serviceLauncher = {}, networkReady = { true }, transferFactory = { file, _, _ ->
                ControlledTransfer(file).also { tasks.add(it); firstTransfer.complete(it) }
            }, artworkGenerator = { video, image, poster -> artworkHandler(video, image, poster) })
        downloads.awaitInitialized()
    }

    @After fun tearDown() = runBlocking {
        tasks.forEach { it.release.countDown() }
        releaseArtwork.countDown()
        withTimeout(10_000) { downloads.closeAndJoin() }
        library.close()
        directory.listFiles()?.forEach { it.delete() }; directory.delete()
        context.deleteDatabase("offline-gate.db")
        context.deleteDatabase("offline-gate-library.db")
        Unit
    }

    @Test fun downloadedFilmUsesTheCurrentXtreamLinkAndResumesWithoutTheProvider() = runBlocking {
        val film = Channel("film", "tv", "42", "movie", "The Crossing", extension = "mkv", year = "2024")
        library.stage(listOf(film))
        library.commitCatalogue("tv", setOf("movie"))
        library.progress(film, 130_000, 1_800_000)

        val saved = downloads.enqueue(film)
        assertEquals(saved.id, downloads.enqueue(film).id)
        assertEquals(1, downloads.state.value.items.size)
        assertTrue(saved.isVod)
        assertEquals(130_000L, saved.position)
        assertNotEquals(offlineId(channel, programme), saved.id)
        library.saveSource("tv", "Family TV", "xtream", Connection("https://new.example", "new-user", "new-password"))
        downloads.attachService(host)
        val task = withTimeout(5000) { firstTransfer.await().also { it.started.await() } }
        assertEquals("https://new.example/movie/new-user/new-password/42.mkv", task.mediaAddress)
        task.completed = true
        task.release.countDown()
        val ready = withTimeout(5000) { downloads.state.first { it.items.singleOrNull()?.status == OfflineStatus.Ready } }.items.single()
        assertEquals(1_800_000L, ready.duration)
        assertEquals("", downloads.store.record(ready.id)!!.urlCipher)
        downloads.saveProgress(saved.id, 650_000L)
        withTimeout(5000) { downloads.state.first { it.items.single().position == 650_000L } }
        assertEquals(650_000L, library.item(film.id)!!.position)
        assertFalse(library.saveOfflineMedia(saved.copy(title = "Another film"), 0, Long.MAX_VALUE))
        library.deleteSource("tv")
        val local = downloads.readyItem(saved.id)!!
        assertEquals(650_000L, local.first.position)
        assertEquals("video", local.second.extension)
        assertTrue(local.second.isFile)
        downloads.remove(ready.id)
        withTimeout(5000) { downloads.state.first { it.items.isEmpty() } }
        assertFalse(local.second.exists())
    }

    @Test fun episodeUsesItsOwnSeasonAndSourceAndDownloadsDoNotCaptureLiveOrPlaylistLinks() = runBlocking {
        val series = Channel("show", "tv", "73", "series", "At sea")
        val episode = Channel("ep", "tv", "23", "episode", "The port", parentId = series.id, season = 2, episode = 3)
        library.stage(listOf(series))
        library.commitCatalogue("tv", setOf("series"))
        library.saveEpisodes(series, listOf(episode))
        val source = library.source("tv")
        assertFalse(canDownloadOffline(channel, source))
        assertFalse(canDownloadOffline(series, source))
        assertFalse(canDownloadOffline(episode.copy(extension = "m3u8"), source))
        assertFalse(canDownloadOffline(episode.copy(available = false), source))
        assertFalse(canDownloadOffline(episode.copy(sourceId = "another"), source))

        val saved = downloads.enqueue(episode)
        assertEquals("S2 E3 · At sea", saved.channelName)
        assertTrue(saved.matchesMedia(episode))
        downloads.saveVodPosition(episode, 250_000, 1_800_000)
        withTimeout(5000) { downloads.state.first { it.items.singleOrNull()?.position == 250_000L } }
        downloads.attachService(host)
        val task = withTimeout(5000) { firstTransfer.await().also { it.started.await() } }
        assertTrue(task.mediaAddress.endsWith("/23.mp4"))
        assertTrue(task.mediaAddress.contains("/series/"))
        task.completed = true
        task.release.countDown()
        val completed = withTimeout(5000) { downloads.state.first { it.items.singleOrNull()?.status == OfflineStatus.Ready } }.items.single()
        assertEquals(1_800_000L, completed.duration)
        assertEquals(250_000L, completed.position)
    }

    private suspend fun savedPlexFilm(): Pair<OfflineItem, File> {
        val link = PlexLink(PlexAccount("1", "Alice", PlexAccess("device", "alice")),
            PlexServer("machine", "Home", listOf("https://10-1-2-3.media.plex.direct:32400"), PlexAccess("device", "server")), setOf("8"))
        library.saveSource("home", "Home", "plex", link.connection())
        val film = Channel("plex-id", "home", "42", "movie", "The Crossing")
        library.stage(listOf(film))
        library.commitCatalogue("home")
        val saved = downloads.enqueue(film)
        assertTrue(saved.plex)
        assertEquals("", downloads.store.record(saved.id)!!.urlCipher)
        val file = downloads.file(saved.id, "video")
        file.writeBytes(ByteArray(1024))
        downloads.store.authorizeSection(saved.id, "8")
        downloads.store.complete(saved.id, file.length(), 90_000)
        assertNotNull(downloads.readyItem(saved.id))
        return saved to file
    }

    @Test fun removingDownloadAccessRevokesOnlyTheLocalCopyEvenIfTheFilmRemainsStreamable() = runBlocking {
        val (saved, file) = savedPlexFilm()
        try {
            repository.plex.updateDownloadAccess("home", listOf(PlexLibrary("8", "Films", "movie", false)))
            repository.changed()
            assertNull(downloads.readyItem(saved.id))
            withTimeout(5000) { while (file.exists()) kotlinx.coroutines.delay(10) }
            assertTrue(library.item(saved.mediaId)!!.available)
        } finally {
            repository.forgetPlex("home")
        }
    }

    @Test fun signingOutRevokesTheLocalPlexCopyAndRemovesItsFile() = runBlocking {
        val (saved, file) = savedPlexFilm()
        repository.forgetPlex("home")

        assertNull(downloads.readyItem(saved.id))
        withTimeout(5000) { while (file.exists()) kotlinx.coroutines.delay(10) }
        assertNull(downloads.item(saved.id))
    }

    @Test fun travelCheckFlagsAnUnreadableCopyWithoutOpeningTheProviderOrDeletingIt() = runBlocking {
        val saved = downloads.enqueue(channel, programme, initialPosition = 130_000)
        assertEquals(130_000L, saved.position)
        val corrupt = downloads.file(saved.id, "ts")
        corrupt.writeBytes(ByteArray(188 * 8))
        downloads.store.complete(saved.id, corrupt.length())

        val report = downloads.checkFiles()

        assertTrue(report.contains("Missing or damaged files"))
        assertTrue(report.contains(programme.title))
        assertTrue(corrupt.exists())
        assertTrue(tasks.isEmpty())
        assertEquals(130_000L, downloads.store.record(saved.id)!!.item.position)
    }

    @Test fun streamingAndOfflineSharePositionsAndRemovingAFinishedCopyDoesNotRestoreOldProgress() = runBlocking {
        val saved = downloads.enqueue(channel, programme)
        val watchedAt = System.currentTimeMillis() - 1_000
        val poster = "https://example.test/poster.jpg"
        library.saveArchive(channel, programme.copy(poster = poster), 250_000, watchedAt)
        downloads.saveStreamPosition(channel, programme, 250_000, watchedAt)
        withTimeout(5000) { downloads.state.first { it.items.singleOrNull()?.position == 250_000L } }

        downloads.store.complete(saved.id, 100L)
        downloads.saveProgress(saved.id, 350_000)
        withTimeout(5000) { downloads.state.first { it.items.singleOrNull()?.position == 350_000L } }
        assertEquals(350_000L, library.archivePosition(channel.id, programme))
        assertEquals(poster, library.archiveResumes().single().programme.poster)

        downloads.saveProgress(saved.id, programme.duration)
        withTimeout(5000) { downloads.state.first { it.items.singleOrNull()?.watched == true } }
        downloads.remove(saved.id)
        withTimeout(5000) { downloads.state.first { it.items.isEmpty() } }
        assertEquals(0L, library.archivePosition(channel.id, programme))
        assertTrue(library.archiveResumes().isEmpty())
        assertTrue(tasks.isEmpty())
    }

    @Test fun savedCopiesCannotReplaceProgressForADifferentListingOrANewerSave() = runBlocking {
        val saved = downloads.enqueue(channel, programme)
        val now = System.currentTimeMillis()
        library.saveArchive(channel, programme, 100_000, now)
        assertFalse(library.saveOfflineArchive(saved.copy(title = "A replacement programme"), 200_000, now + 1))
        assertFalse(library.saveOfflineArchive(saved, 300_000, now - 1))
        assertEquals(100_000L, library.archivePosition(channel.id, programme))
    }

    @Test fun timeRemainingUsesOnlyNewBytesAndRestartsWhenTheProviderResetsTheFile() {
        val estimate = TransferEstimate()
        assertEquals(0L, estimate.secondsRemaining(500L, 1000L, 0))
        assertEquals(0L, estimate.secondsRemaining(550L, 1000L, 1_000))
        assertEquals(6L, estimate.secondsRemaining(700L, 1000L, 4_000))
        assertEquals(0L, estimate.secondsRemaining(750L, -1L, 5_000))
        assertEquals(0L, estimate.secondsRemaining(0L, 1000L, 8_000))
        assertEquals(5L, estimate.secondsRemaining(500L, 1000L, 13_000))
        assertEquals(0L, estimate.secondsRemaining(1000L, 1000L, 18_000))
    }

    @Test fun startingStreamingWaitsForTheDownloadConnectionToActuallyClose() = runBlocking {
        val saved = downloads.enqueue(channel, programme)
        downloads.attachService(host)
        val task = withTimeout(5000) { firstTransfer.await().also { it.started.await() } }

        downloads.reserveStreaming()
        withTimeout(5000) { task.cancelRequested.await() }
        val stopped = async(start = CoroutineStart.UNDISPATCHED) { downloads.awaitDownloadStopped() }
        val upstream = CountingDataSource()
        val playerSource = downloads.playbackHttpFactory(DataSource.Factory { upstream }).createDataSource()

        assertFalse(stopped.isCompleted)
        assertThrows(IOException::class.java) { playerSource.open(DataSpec(Uri.parse("https://provider.example/live"))) }
        assertEquals(0, upstream.opens.get())
        task.release.countDown()
        withTimeout(5000) { stopped.await() }
        playerSource.open(DataSpec(Uri.parse("https://provider.example/live")))
        assertEquals(1, upstream.opens.get())
        playerSource.close()
        val queued = withTimeout(5000) { downloads.state.first { it.items.singleOrNull()?.status == OfflineStatus.Queued } }
        assertEquals(1024L, queued.items.single().bytes)
        assertEquals(saved.id, queued.items.single().id)
    }

    @Test fun stalePlaybackRequestsCannotOpenAfterAReservationChanges() {
        val upstream = CountingDataSource()
        downloads.reserveStreaming()
        val stale = downloads.playbackHttpFactory(DataSource.Factory { upstream }).createDataSource()
        downloads.releaseStreaming()
        downloads.reserveStreaming()

        assertThrows(IOException::class.java) { stale.open(DataSpec(Uri.parse("https://provider.example/live"))) }
        assertEquals(0, upstream.opens.get())
        assertTrue(downloads.state.value.streaming)
    }

    @Test fun anOpenPlaybackConnectionKeepsDownloadsWaitingEvenAfterPlaybackReleasesItsReservation() = runBlocking {
        downloads.reserveStreaming()
        val upstream = CountingDataSource()
        val playerSource = downloads.playbackHttpFactory(DataSource.Factory { upstream }).createDataSource()
        playerSource.open(DataSpec(Uri.parse("https://provider.example/live")))
        downloads.releaseStreaming()
        downloads.enqueue(channel, programme)
        downloads.attachService(host)

        val waiting = withTimeout(5000) { downloads.state.first { it.message.contains("waiting while TV") } }
        assertTrue(waiting.streaming)
        assertFalse(firstTransfer.isCompleted)
        playerSource.close()
        val task = withTimeout(5000) { firstTransfer.await().also { it.started.await() } }
        assertFalse(downloads.state.value.streaming)
        downloads.pause(downloads.state.value.items.single().id)
        task.release.countDown()
        withTimeout(5000) { downloads.awaitDownloadStopped() }
    }

    @Test fun removingAnActiveDownloadWaitsForCloseAndDeletesOnlyItsOwnFile() = runBlocking {
        val saved = downloads.enqueue(channel, programme)
        val unrelated = File(directory, "keep-me.txt").apply { writeText("Unrelated file") }
        downloads.attachService(host)
        val task = withTimeout(5000) { firstTransfer.await().also { it.started.await() } }

        downloads.remove(saved.id)
        withTimeout(5000) { task.cancelRequested.await() }
        assertTrue(downloads.file(saved.id, "part").exists())
        assertNotNull(downloads.store.record(saved.id))
        task.release.countDown()

        withTimeout(5000) { downloads.state.first { it.items.isEmpty() } }
        assertFalse(downloads.file(saved.id, "part").exists())
        assertNull(downloads.store.record(saved.id))
        assertEquals("Unrelated file", unrelated.readText())
    }

    @Test fun aLongDownloadTimeoutStaysPausedUntilTheUserResumesIt() = runBlocking {
        downloads.enqueue(channel, programme)
        downloads.attachService(host)
        val task = withTimeout(5000) { firstTransfer.await().also { it.started.await() } }
        task.timedOut = true
        task.release.countDown()

        val paused = withTimeout(5000) { downloads.state.first { it.items.singleOrNull()?.status == OfflineStatus.Paused } }
        withTimeout(5000) { idle.await() }
        assertTrue(paused.items.single().error.contains("Tap Resume"))
        assertEquals(1024L, paused.items.single().bytes)
        assertEquals(1, tasks.size)
    }

    @Test fun aDatabaseFailurePausesTheVisibleQueueAndStopsWithoutARetryLoop() = runBlocking {
        downloads.enqueue(channel, programme)
        downloads.attachService(host)
        val task = withTimeout(5000) { firstTransfer.await().also { it.started.await() } }
        downloads.store.writableDatabase.execSQL("DROP TABLE downloads")
        task.release.countDown()

        val paused = withTimeout(5000) { downloads.state.first { it.message.contains("storage could not be updated") } }
        withTimeout(5000) { idle.await(); downloads.awaitDownloadStopped() }

        assertEquals(OfflineStatus.Paused, paused.items.single().status)
        assertFalse(downloads.needsService())
        assertEquals(1, tasks.size)
    }

    @Test fun completedVideoReleasesStreamingBeforeArtworkAndRemovalCleansTheLocalPicture() = runBlocking {
        val artworkStarted = CompletableDeferred<Unit>()
        val poster = "https://provider.example/image.jpg?token=private-art-token"
        artworkHandler = { video, image, requestedPoster ->
            assertTrue(video.isFile)
            assertEquals(poster, requestedPoster)
            artworkStarted.complete(Unit)
            check(releaseArtwork.await(10, TimeUnit.SECONDS))
            image.writeBytes(byteArrayOf(1, 2, 3))
            true
        }
        val saved = downloads.enqueue(channel, programme.copy(poster = poster))
        downloads.attachService(host)
        val task = withTimeout(5000) { firstTransfer.await().also { it.started.await() } }
        task.completed = true
        task.release.countDown()
        withTimeout(5000) { artworkStarted.await() }
        assertTrue(downloads.needsService())

        downloads.reserveStreaming()
        withTimeout(1000) { downloads.awaitDownloadStopped() }
        val upstream = CountingDataSource()
        val playerSource = downloads.playbackHttpFactory(DataSource.Factory { upstream }).createDataSource()
        playerSource.open(DataSpec(Uri.parse("https://provider.example/live")))
        assertEquals(1, upstream.opens.get())
        playerSource.close()
        assertEquals(OfflineStatus.Ready, downloads.item(saved.id)?.status)
        releaseArtwork.countDown()

        val pictured = withTimeout(5000) { downloads.state.first { it.items.singleOrNull()?.artworkPath?.isNotBlank() == true } }.items.single()
        assertEquals(downloads.file(saved.id, "jpg").absolutePath, pictured.artworkPath)
        assertEquals("", downloads.store.record(saved.id)!!.posterCipher)
        assertEquals(pictured.artworkPath, downloads.readyItem(saved.id)!!.first.artworkPath)
        downloads.file(saved.id, "tmp").writeBytes(byteArrayOf(4))
        downloads.remove(saved.id)
        withTimeout(5000) { downloads.state.first { it.items.isEmpty() } }
        assertFalse(downloads.file(saved.id, "ts").exists())
        assertFalse(downloads.file(saved.id, "jpg").exists())
        assertFalse(downloads.file(saved.id, "tmp").exists())
    }

    @Test fun aMissingPosterOrFrameNeverMakesTheCompletedVideoFail() = runBlocking {
        artworkHandler = { _, _, _ -> throw IOException("Artwork unavailable") }
        val saved = downloads.enqueue(channel, programme)
        downloads.attachService(host)
        val task = withTimeout(5000) { firstTransfer.await().also { it.started.await() } }
        task.completed = true
        task.release.countDown()

        withTimeout(5000) { idle.await() }

        assertEquals(OfflineStatus.Ready, downloads.item(saved.id)?.status)
        assertEquals("", downloads.item(saved.id)?.artworkPath)
        assertNotNull(downloads.readyFile(saved.id))
    }

    private class ControlledTransfer(private val partial: File) : OfflineTransferTask {
        val started = CompletableDeferred<Unit>()
        val cancelRequested = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        @Volatile var timedOut = false
        @Volatile var mediaAddress = ""
        @Volatile var completed = false
        override fun download(url: String, resume: OfflineResume, onCheckpoint: (OfflineTransferProgress) -> Unit,
                              shouldContinue: () -> Boolean): OfflineTransferResult {
            mediaAddress = url
            partial.writeBytes(ByteArray(1024))
            onCheckpoint(OfflineTransferProgress(0, 4096, "\"archive\"", ""))
            started.complete(Unit)
            check(release.await(10, TimeUnit.SECONDS)) { "The test did not release the transfer." }
            if (completed) return OfflineTransferResult(partial.length(), partial.length(), 1_800_000, "\"archive\"", "")
            throw OfflineTransferPaused(timedOut)
        }
        override fun cancel() {
            cancelRequested.complete(Unit)
            check(release.await(10, TimeUnit.SECONDS)) { "The test did not close the transfer." }
        }
    }

    private class CountingDataSource : DataSource {
        val opens = AtomicInteger()
        override fun addTransferListener(transferListener: TransferListener) = Unit
        override fun open(dataSpec: DataSpec): Long { opens.incrementAndGet(); return -1 }
        override fun read(buffer: ByteArray, offset: Int, length: Int): Int = -1
        override fun getUri(): Uri? = null
        override fun close() = Unit
    }
}
