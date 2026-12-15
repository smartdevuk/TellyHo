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
class ArchiveResumeTest {
    private val now = 1_800_000_000_000L
    private val channel = Channel(id = "family", sourceId = "provider", name = "Family HD", key = "101", epg = "family", catchupDays = 3)
    private val show = Programme("provider", "family", "The crossing", now - 7_200_000, now - 3_600_000)
    private val context: Context get() = ApplicationProvider.getApplicationContext()
    private lateinit var store: LibraryStore
    private val db = "archive-resume.db"
    private val saved = OfflineItem(offlineId(channel, show), "provider", "101", "family", "Family HD", show.title,
        show.start, show.end, status = OfflineStatus.Ready, position = 45_000, positionUpdatedAt = now - 10)

    @Before fun setUp() {
        context.deleteDatabase(db)
        store = LibraryStore(context, TestSecrets(), db)
        store.writableDatabase.execSQL("INSERT INTO sources(id,name,type,connection) VALUES('provider','Family','xtream','fixture')")
        store.stage(listOf(channel))
        store.commitCatalogue(channel.sourceId)
    }

    @After fun clear() {
        store.close()
        context.deleteDatabase(db)
    }

    @Test fun laterProgressForOneProgrammeCannotBeOverwrittenByEarlierSavesOrLeakToNextShow() {
        store.saveArchive(channel, show, 230_000, now)
        store.saveArchive(channel, show, 42_000, now - 2)
        assertEquals(230_000L, store.archivePosition(channel.id, show))
        assertEquals(0L, store.archivePosition(channel.id, show.copy(start = show.start + 1000)))
        assertEquals(0L, store.archivePosition(channel.id, show.copy(title = "Schedule correction")))
        assertEquals("The crossing", store.archiveResumes(now).single().programme.title)
        assertTrue(store.archiveResumes(now + 3 * 86_400_000L).isEmpty())
        store.saveArchive(channel, show, show.duration, now + 1)
        assertTrue(store.archiveResumes(now + 1).isEmpty())
        assertEquals(0L, store.archivePosition(channel.id, show))
        assertEquals(show.duration, store.archivePosition(channel.id, show, includeCompleted = true))
    }

    @Test fun theReadyFilmAndItsOnlinePositionHaveOneResumeCardButReusedIdsDoNotMerge() {
        val film = Channel("film", "provider", "21", "movie", "Paper skies", position = 180_000L, progressDuration = 3_600_000L, updatedAt = now)
        val copy = saved.copy(id = offlineId(film), mediaId = film.id, mediaType = film.type,
            channelKey = film.key, title = film.name, position = 120_000L)
        val state = LibraryState(unfinished = listOf(film))
        val resume = resumeEntries(state, listOf(copy)).single()
        assertEquals(copy, resume.offline)
        assertEquals(film.position, resume.position)
        assertEquals(2, resumeEntries(state, listOf(copy.copy(title = "Other film"))).size)
        assertTrue(resumeEntries(state, listOf(copy.copy(position = copy.duration, positionUpdatedAt = now + 1))).isEmpty())
    }

    @Test fun correctedGuideTitlesDoNotPlayAnUnrelatedDownloadFromTheSameSlot() {
        store.saveArchive(channel, show.copy(title = "A new listing"), 120_000, now)
        val entries = resumeEntries(LibraryState(catchupProgress = store.archiveResumes(now)), listOf(saved))
        assertEquals(2, entries.size)
        assertNotNull(entries.first { it.title == "A new listing" }.archive)
        assertEquals(saved, entries.first { it.title == show.title }.offline)
    }

    @Test fun unstartedEpisodeUsesTheMatchingReadyVersionEvenWhenTheStreamDefaultsToPlex() {
        val iptv = Channel("episode", "provider", "21", "episode", "Rain", season = 2, episode = 3)
        val plex = iptv.copy(sourceId = "plex", id = "p", key = "22")
        val entry = plex.copy(copies = listOf(plex, iptv), updatedAt = now, seriesTitle = "Weather")
        val copy = saved.copy(id = offlineId(iptv), mediaId = iptv.id, mediaType = iptv.type,
            channelKey = iptv.key, title = iptv.name, position = 0, positionUpdatedAt = 0)
        val state = LibraryState(unfinished = listOf(entry))
        val card = resumeEntries(state, listOf(copy)).single()
        assertTrue(card.nextEpisode)
        assertEquals(copy, card.offline)
        assertEquals("S2 · E3 · Offline", card.caption)
        assertNull(resumeEntries(state, listOf(copy.copy(title = "Another episode"))).single().offline)
        val paused = resumeEntries(state, listOf(copy.copy(position = 75_000, positionUpdatedAt = now + 5))).single()
        assertFalse(paused.nextEpisode)
        assertEquals(75_000L, paused.position)
    }

    @Test fun aNewerEpisodeHidesAnOlderPausedDownloadOnlyWhileTheLibraryStillMatches() {
        val parent = Channel("series", "provider", "30", "series", "Weather")
        val first = Channel("first", "provider", "31", "episode", "Rain", parentId = parent.id, season = 1, episode = 1)
        val second = first.copy(id = "second", key = "32", name = "Wind", episode = 2)
        val third = first.copy(id = "third", key = "33", name = "Sun", episode = 3)
        val copy = saved.copy(id = offlineId(first), mediaId = first.id, mediaType = first.type,
            channelKey = first.key, title = first.name)
        store.stage(listOf(parent))
        store.commitCatalogue(parent.sourceId, setOf("series"))
        store.saveEpisodes(parent, listOf(first, second, third))
        store.progress(second, 300_000, 300_000, now)
        val copies = listOf(copy)
        val state = LibraryState(unfinished = store.unfinished(), supersededEpisodeDownloads = store.supersededEpisodeDownloads(copies))
        assertEquals(third.id, resumeEntries(state, copies).single().id)
        assertTrue(store.supersededEpisodeDownloads(listOf(copy.copy(title = "Other"))).isEmpty())
        store.deleteSource(parent.sourceId)
        assertTrue(store.supersededEpisodeDownloads(copies).isEmpty())
        assertEquals(copy, resumeEntries(LibraryState(), copies).single().offline)
    }

    @Test fun oneCardPrefersTheReadyCopyAndLatestPositionAndDoesNotRequireAProvider() {
        store.saveArchive(channel, show, 120_000, now)
        val state = LibraryState(catchupProgress = store.archiveResumes(now))
        val entry = resumeEntries(state, listOf(saved)).single()
        assertEquals(saved.id, entry.offline?.id)
        assertEquals(120_000L, entry.position)
        assertEquals(120_000L, store.positionForOffline(saved))
        val newer = saved.copy(positionUpdatedAt = now + 1, position = 10_000L)
        assertEquals(10_000L, store.positionForOffline(newer))
        assertEquals(10_000L, resumeEntries(state, listOf(newer)).single().position)
        assertTrue(resumeEntries(state, listOf(newer.copy(position = show.duration))).isEmpty())
        store.deleteSource(channel.sourceId)
        assertTrue(store.archiveResumes(now).isEmpty())
        assertEquals(45_000L, store.positionForOffline(saved))
    }

    @Test fun onlyMatchingLiveAlternativesFromTheSameProviderCanBeRemembered() {
        val other = channel.copy(id = "other", name = "Family FHD")
        assertTrue(sameStation(channel, other))
        assertFalse(sameStation(channel, other.copy(sourceId = "another")))
        assertFalse(sameStation(channel, other.copy(name = "Family +1")))
        assertFalse(sameStation(channel, other.copy(available = false)))
        assertFalse(sameStation(channel, other.copy(type = "movie")))
    }
}
