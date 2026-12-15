package app.tellyho.player

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class LiveStationTest {
    private val bbc = Channel("live", "local", "1", name = "|UK| BBC ONE FHD (50 FPS)", epg = "BBCOne.uk")

    @Test fun recoveryFindsClockAndCodecVariantsWithoutMixingRegionalOrTimeshiftedChannels() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val filename = "live-station-test.db"
        app.deleteDatabase(filename)
        val store = LibraryStore(app, TestSecrets(), filename)
        try {
            store.writableDatabase.execSQL("INSERT INTO sources(id,name,type,connection) VALUES('local','TV','xtream','test')")
            val matches = listOf(
                bbc.copy(id = "uhd", key = "2", name = "GB: BBC 1 UHD [HEVC]", epg = ""),
                bbc.copy(id = "hd", key = "3", name = "BBC1HD", catchupDays = 5),
                bbc.copy(id = "backup", key = "4", name = "🇬🇧 BBC One · Full HD 1080p50 Backup 2"),
            )
            val others = listOf(
                bbc.copy(id = "regional", key = "5", name = "BBC One", epg = "bbconewales.uk"),
                bbc.copy(id = "plus", key = "6", name = "BBC One", epg = "BBCOnePlus1.uk"),
                bbc.copy(id = "news", key = "7", name = "BBC News HD"),
                bbc.copy(id = "two", key = "8", name = "BBC Two FHD"),
                bbc.copy(id = "one", key = "9", name = "BBC1 + 1"),
            )
            store.stage(listOf(bbc) + matches + others)
            store.commitCatalogue("local")
            store.toggleFavourite(bbc)

            val alternatives = store.channelAlternatives(bbc)

            assertEquals(listOf("hd", "backup", "uhd"), alternatives.map { it.id })
            assertEquals("live", store.favourites().single().itemId)
        } finally {
            store.close()
            app.deleteDatabase(filename)
        }
    }

    @Test fun skyFootballAllowsShortBrandingButNeverOtherSportsOrNumberedEventFeeds() {
        val football = bbc.copy(name = "[UK] Sky Sports Football HD", epg = "sports.uk")

        for (name in listOf("Sky Football FHD", "GB | Sky Sport Football UHD", "SkySportsFootball 4K 50FPS", "Sky Spts Football HEVC")) {
            assertTrue(name, sameStation(football, football.copy(name = name)))
        }
        for (name in listOf("Sky Sports Premier League HD", "Sky Football 2", "Sky Sports Football +1", "Sky Sports Main Event", "Sky Football Extra", "DE: Sky Football")) {
            assertFalse(name, sameStation(football, football.copy(name = name)))
        }
    }
}
