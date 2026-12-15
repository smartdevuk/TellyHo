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
class LibraryStoreCatalogueTest {
    private lateinit var context: Context
    private lateinit var store: LibraryStore

    @Before fun openIsolatedLibrary() {
        context = ApplicationProvider.getApplicationContext()
        context.deleteDatabase("isolated-catalogue-sections.db")
        store = LibraryStore(context, TestSecrets(), "isolated-catalogue-sections.db")
    }
    @After fun closeIsolatedLibrary() { store.close(); context.deleteDatabase("isolated-catalogue-sections.db") }
    private fun source(id: String = "tv") {
        store.saveSource(id, "Family TV", "xtream", Connection("https://provider.example", "user", "private-password"))
    }
    private fun channel(key: String, name: String = "BBC One FHD", type: String = "live", sourceId: String = "tv") =
        Channel(id = "$sourceId-$key", sourceId = sourceId, key = key, name = name, type = type,
            epg = if (type == "live") name else "", category = "Saved category", catchupDays = if (type == "live") 7 else 0)

    @Test fun updatingFilmsKeepsLiveFavouritesTheirOrderAndOtherSectionsUnchanged() {
        source(); source("other")
        val first = channel("one")
        val second = channel("two", "BBC Two FHD")
        val oldFilm = channel("film", "Old film", "movie")
        val series = channel("series", "Saved series", "series")
        val other = channel("other-film", "Other provider film", "movie", "other")
        store.stage(listOf(first, second, oldFilm, series, other))
        store.commitCatalogue("tv"); store.commitCatalogue("other")
        store.toggleFavourite(first); store.toggleFavourite(second)
        store.orderFavourites(store.favourites().map { it.id }.reversed())
        val favourites = store.favourites()
        store.recordLive(first.id, 1000)
        val newFilm = channel("new-film", "New film", "movie")
        store.stage(listOf(newFilm))

        store.commitCatalogue("tv", setOf("movie"))

        assertEquals(favourites, store.favourites())
        assertEquals(listOf(first.id), store.recent().map { it.id })
        assertEquals(setOf(first.id, second.id), store.library("live").map { it.id }.toSet())
        assertEquals(listOf(series), store.library("series"))
        assertEquals(setOf(newFilm.id, other.id), store.library("movie").map { it.id }.toSet())
        assertNull(store.item(oldFilm.id))
    }

    @Test fun discardingAPartialFilmImportKeepsItOutOfALaterLiveRefresh() {
        source()
        val oldLive = channel("one")
        val oldFilm = channel("film", "Saved film", "movie")
        store.stage(listOf(oldLive, oldFilm)); store.commitCatalogue("tv")
        store.toggleFavourite(oldLive)
        val favouriteId = store.favourites().single().id
        val refreshedLive = channel("new-one")
        val partialFilm = channel("partial-film", "Incomplete film", "movie")
        store.stage(listOf(refreshedLive, partialFilm))

        store.clearStaging("tv", "movie")
        store.commitCatalogue("tv", setOf("live"))

        assertEquals(listOf(oldFilm), store.library("movie"))
        assertNull(store.item(partialFilm.id))
        assertEquals(favouriteId, store.favourites().single().id)
        assertEquals(refreshedLive.id, store.favourites().single().channel?.id)
    }

    @Test fun emptyResponsesCannotEraseAnExistingSectionOrPartiallyCommitOtherSelectedSections() {
        source()
        val live = channel("one")
        val film = channel("film", "Saved film", "movie")
        store.stage(listOf(live, film)); store.commitCatalogue("tv")
        store.toggleFavourite(live)
        val favourites = store.favourites()
        store.stage(listOf(channel("replacement", "New live channel")))

        assertThrows(IllegalArgumentException::class.java) { store.commitCatalogue("tv", setOf("live", "movie")) }

        assertEquals(listOf(film), store.library("movie"))
        assertEquals(listOf(live.id), store.library("live").map { it.id })
        assertEquals(favourites, store.favourites())
        assertNull(store.item("tv-replacement"))
    }

    @Test fun initialEmptyOptionalSectionsAreAllowedButAnEmptyLiveSectionIsNot() {
        source()

        store.commitCatalogue("tv", setOf("movie"))
        store.commitCatalogue("tv", setOf("series"))
        assertThrows(IllegalArgumentException::class.java) { store.commitCatalogue("tv", setOf("live")) }

        assertTrue(store.library("movie").isEmpty())
        assertTrue(store.library("series").isEmpty())
        assertTrue(store.library("live").isEmpty())
    }

    @Test fun committingOneSectionDoesNotConsumeAnotherSectionsStagedRows() {
        source()
        val live = channel("one")
        val film = channel("film", "Film", "movie")
        store.stage(listOf(live, film))

        store.commitCatalogue("tv", setOf("movie"))
        store.commitCatalogue("tv", setOf("live"))

        assertEquals(listOf(live), store.library("live"))
        assertEquals(listOf(film), store.library("movie"))
    }
}
