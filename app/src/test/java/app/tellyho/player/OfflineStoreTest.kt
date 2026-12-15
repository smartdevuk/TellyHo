package app.tellyho.player

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class OfflineStoreTest {
    private lateinit var context: Context
    private lateinit var store: OfflineStore
    private val source = Source("tv", "Family TV", "xtream")
    private val channel = Channel(id = "import-id", sourceId = "tv", key = "42", name = "BBC Two", epg = "bbc2", catchupDays = 7)
    private val now = 1_800_000_000_000L
    private val programme = Programme("tv", "bbc2", "A complete programme", now - 3_600_000, now - 1_800_000)
    private val privateUrl = "https://provider.example/timeshift/private-user/private-password/30/date/42.ts"

    @Before fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        context.deleteDatabase("offline-store-test.db")
        store = OfflineStore(context, TestSecrets(), "offline-store-test.db")
    }
    @After fun tearDown() { store.close(); context.deleteDatabase("offline-store-test.db") }
    private fun item() = OfflineItem(offlineId(channel, programme), "tv", "42", "bbc2", channel.name, programme.title,
        programme.start, programme.end, "Saved synopsis", -20_000)

    @Test fun onlyFinishedXtreamCatchupCanBeSavedAndIdentitySurvivesCatalogueReplacement() {
        assertTrue(canDownloadOffline(channel, programme, source, now))
        assertFalse(canDownloadOffline(channel, programme.copy(end = now + 1000), source, now))
        assertFalse(canDownloadOffline(channel, programme, source.copy(type = "m3u"), now))
        assertFalse(canDownloadOffline(channel, programme, null, now))
        assertFalse(canDownloadOffline(channel.copy(catchupDays = 0), programme, source, now))
        assertFalse(canDownloadOffline(channel, programme.copy(start = now - 8 * 86_400_000L), source, now))
        assertFalse(canDownloadOffline(channel, programme.copy(sourceId = "another-provider"), source, now))
        assertEquals(offlineId(channel, programme), offlineId(channel.copy(id = "new-import-id"), programme.copy(title = "Updated title")))
        assertNotEquals(offlineId(channel, programme), offlineId(channel.copy(sourceId = "another-provider"), programme))
    }

    @Test fun queuedDownloadsPersistEncryptedAddressesAndDoNotDuplicateTheSameProgramme() {
        val first = item()
        store.save(first, privateUrl, now)
        store.save(first.copy(title = "Changed guide title"), privateUrl, now + 1)
        store.close()

        store = OfflineStore(context, TestSecrets(), "offline-store-test.db")

        assertEquals(listOf(first), store.all())
        val record = store.record(first.id)!!
        assertNotEquals(privateUrl, record.urlCipher)
        assertFalse(record.urlCipher.contains("private-password"))
        assertEquals(privateUrl, store.url(record))
    }

    @Test fun interruptedDownloadsBecomePausedWithTheirResumeMetadataPreserved() {
        val saved = store.save(item(), privateUrl, now)
        store.status(saved.id, OfflineStatus.Downloading)
        store.checkpoint(saved.id, 1024, 4096, "\"same-archive\"", "Fri, 11 Dec 2026 12:00:00 GMT")

        store.recoverInterrupted()

        val record = store.record(saved.id)!!
        assertEquals(OfflineStatus.Paused, record.item.status)
        assertEquals(1024L, record.item.bytes)
        assertEquals(4096L, record.item.totalBytes)
        assertEquals("\"same-archive\"", record.etag)
        assertTrue(record.item.error.contains("Resume"))
    }

    @Test fun completedCopiesKeepSnapshotsAndProgressWithoutRetainingProviderSecrets() {
        val saved = store.save(item(), privateUrl, now)
        store.checkpoint(saved.id, 8192, 8192, "\"archive\"", "Fri, 11 Dec 2026 12:00:00 GMT")
        store.status(saved.id, OfflineStatus.Downloading)

        store.complete(saved.id, 8192)
        store.progress(saved.id, 200_000)

        val record = store.record(saved.id)!!
        assertEquals(OfflineStatus.Ready, record.item.status)
        assertEquals("", record.urlCipher)
        assertEquals("", record.etag)
        assertEquals("", record.lastModified)
        assertEquals("BBC Two", record.item.channelName)
        assertEquals("Saved synopsis", record.item.description)
        assertEquals(200_000L, record.item.position)
        assertEquals(8192L, record.item.bytes)
        store.progress(saved.id, Long.MAX_VALUE)
        assertEquals(programme.duration, store.record(saved.id)!!.item.position)
    }

    @Test fun aLateTransferFailureCannotOverwriteAnExplicitPause() {
        val saved = store.save(item(), privateUrl, now)
        store.status(saved.id, OfflineStatus.Paused)

        store.status(saved.id, OfflineStatus.Failed, "The connection stopped.", OfflineStatus.Downloading)

        assertEquals(OfflineStatus.Paused, store.record(saved.id)!!.item.status)
    }

    @Test fun encryptedPosterSnapshotsSurviveCompletionUntilTheLocalPictureIsSaved() {
        val poster = "https://provider.example/poster.jpg?token=private-art-token"
        val saved = store.save(item(), privateUrl, now, posterUrl = poster)
        store.complete(saved.id, 8192)
        store.progress(saved.id, 400_000)
        store.close()
        store = OfflineStore(context, TestSecrets(), "offline-store-test.db")

        val ready = store.record(saved.id)!!
        assertEquals(OfflineStatus.Ready, ready.item.status)
        assertEquals("", ready.urlCipher)
        assertFalse(ready.posterCipher.contains("private-art-token"))
        assertEquals(poster, store.poster(ready))

        store.artworkSaved(saved.id)

        val pictured = store.record(saved.id)!!
        assertEquals("", pictured.posterCipher)
        assertEquals(400_000L, pictured.item.position)
        assertEquals(OfflineStatus.Ready, pictured.item.status)
        assertEquals("", pictured.item.artworkPath)
    }

    @Test fun upgradingTheFirstOfflineDatabaseKeepsSavedProgrammesAndProgress() {
        val saved = item().copy(status = OfflineStatus.Ready, bytes = 8192, totalBytes = 8192, position = 600_000)
        store.close()
        context.deleteDatabase("offline-store-test.db")
        context.openOrCreateDatabase("offline-store-test.db", Context.MODE_PRIVATE, null).use { old ->
            old.execSQL("CREATE TABLE downloads(id TEXT PRIMARY KEY,sourceId TEXT NOT NULL,channelKey TEXT NOT NULL,epg TEXT NOT NULL,channelName TEXT NOT NULL,title TEXT NOT NULL,start INTEGER NOT NULL,end INTEGER NOT NULL,description TEXT NOT NULL,archiveOffset INTEGER NOT NULL,status TEXT NOT NULL,bytes INTEGER NOT NULL,totalBytes INTEGER NOT NULL,position INTEGER NOT NULL,error TEXT NOT NULL,urlCipher TEXT NOT NULL,etag TEXT NOT NULL,lastModified TEXT NOT NULL,queuedAt INTEGER NOT NULL)")
            old.execSQL("CREATE INDEX offline_queue ON downloads(status,queuedAt)")
            old.execSQL("INSERT INTO downloads VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)", arrayOf<Any>(saved.id, saved.sourceId,
                saved.channelKey, saved.epg, saved.channelName, saved.title, saved.start, saved.end, saved.description,
                saved.archiveOffset, saved.status.name, saved.bytes, saved.totalBytes, saved.position, "", "", "", "", now))
            old.version = 1
        }

        store = OfflineStore(context, TestSecrets(), "offline-store-test.db")

        assertEquals(listOf(saved), store.all())
        assertEquals("", store.record(saved.id)!!.posterCipher)
        assertEquals(4, store.readableDatabase.version)
    }

    @Test fun prioritisingMovesOnlyQueuedProgrammesAndKeepsTheDisplayedOrderInSync() {
        val current = store.save(item().copy(status = OfflineStatus.Downloading), privateUrl, now)
        val first = store.save(item().copy(id = "a".repeat(64)), privateUrl, now + 1)
        val second = store.save(item().copy(id = "b".repeat(64)), privateUrl, now + 2)
        val priority = store.save(item().copy(id = "c".repeat(64)), privateUrl, now + 3)
        assertEquals(first.id, store.nextQueued()?.item?.id)

        store.prioritise(priority.id)
        store.prioritise(current.id)

        assertEquals(priority.id, store.nextQueued()?.item?.id)
        assertEquals(listOf(current, priority, first, second), store.all())
        store.complete(priority.id, 1200)
        store.prioritise(priority.id)
        assertEquals(first.id, store.nextQueued()?.item?.id)
    }

    @Test fun markingACopyUnwatchedSurvivesALateProgressWrite() {
        val saved = store.save(item().copy(status = OfflineStatus.Ready), privateUrl)
        store.progress(saved.id, saved.duration, now)
        assertTrue(store.record(saved.id)!!.item.watched)
        store.progress(saved.id, 0L, now + 2)
        store.progress(saved.id, saved.duration, now + 1)
        val updated = store.record(saved.id)!!.item
        assertFalse(updated.watched)
        assertEquals(0L, updated.position)
        assertEquals(now + 2, updated.positionUpdatedAt)
    }

    @Test fun posterSnapshotsRejectLocalPathsAndUnboundedAddresses() {
        listOf("file:///private/other-file", "https://provider.example/" + "x".repeat(2048), "https://user:password@provider.example/poster.jpg").forEachIndexed { index, poster ->
            val saved = store.save(item().copy(id = index.toString().repeat(64)), privateUrl, now, posterUrl = poster)
            assertEquals("", store.record(saved.id)!!.posterCipher)
        }
    }
}
