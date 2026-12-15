package app.tellyho.player

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import androidx.activity.ComponentActivity
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w390dp-h844dp-port-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class OfflineUiTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private fun item(status: OfflineStatus, position: Long = 0) = OfflineItem(
        id = "saved-show", sourceId = "tv", channelKey = "one", epg = "one", channelName = "Family TV",
        title = "An island adventure", start = 1_700_000_000_000, end = 1_700_003_600_000,
        description = "A journey around the islands.", archiveOffset = 0, status = status,
        bytes = 52_428_800, totalBytes = 104_857_600, position = position, error = ""
    )
    private fun show(state: OfflineState, play: (OfflineItem) -> Unit = {}, pause: (String) -> Unit = {},
                     resume: (String) -> Unit = {}, remove: (String) -> Unit = {}, wifiOnly: (Boolean) -> Unit = {}, startDownloads: () -> Unit = {}) {
        compose.setContent { TellyHoTheme { OfflineScreen(state, play, pause, resume, remove, wifiOnly, startDownloads) } }
    }

    @Test fun queuedDownloadsWaitForStreamingAndRequireTheExplicitStopTvAction() {
        var started = 0
        var paused = ""
        var played = false
        show(OfflineState(items = listOf(item(OfflineStatus.Queued)), wifiOnly = true, freeBytes = 2_147_483_648, usedBytes = 52_428_800, streaming = true),
            play = { played = true }, pause = { paused = it }, startDownloads = { started++ })

        compose.onNodeWithText("Stop TV & download").performClick()
        compose.onNodeWithText("Pause").performScrollTo().performClick()

        assertEquals(1, started)
        assertEquals("saved-show", paused)
        assertFalse(played)
        compose.onNodeWithText("Play offline").assertDoesNotExist()
    }

    @Test fun readyItemsResumeOfflineAndRemovingACopyRequiresConfirmation() {
        val saved = item(OfflineStatus.Ready, 60_000)
        var played: OfflineItem? = null
        var removed = ""
        show(OfflineState(items = listOf(saved), wifiOnly = true, freeBytes = 2_147_483_648, usedBytes = saved.bytes, streaming = false),
            play = { played = it }, remove = { removed = it })
        compose.onNodeWithText("Ready offline").assertIsDisplayed()
        compose.onNodeWithText(saved.title).assertIsDisplayed()
        compose.onNodeWithContentDescription("Saved artwork for ${saved.title}").assertDoesNotExist()
        compose.onNodeWithText("Resume 1:00").performClick()
        assertEquals(saved, played)

        compose.onNodeWithText("Remove").performClick()
        assertEquals("", removed)
        compose.onNodeWithText("Keep programme").performClick()
        assertEquals("", removed)
        compose.onNodeWithText("Remove").performClick()
        compose.onNodeWithText("Remove copy").performClick()

        assertEquals("saved-show", removed)
    }

    @Test fun partiallyWatchedProgrammesShowWatchProgressAndLocalArtwork() {
        val file = File(compose.activity.cacheDir, "saved-artwork.png")
        val bitmap = Bitmap.createBitmap(160, 90, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        canvas.drawColor(android.graphics.Color.rgb(85, 146, 181))
        canvas.drawRect(0f, 43f, 160f, 90f, Paint().apply { color = android.graphics.Color.rgb(29, 91, 116) })
        canvas.drawOval(60f, 30f, 130f, 58f, Paint().apply { color = android.graphics.Color.rgb(79, 115, 75) })
        file.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        bitmap.recycle()
        val saved = item(OfflineStatus.Ready, 900_000).copy(artworkPath = file.absolutePath)
        show(OfflineState(items = listOf(saved), freeBytes = 2_147_483_648, usedBytes = saved.bytes))

        compose.onNodeWithText("25% watched").assertIsDisplayed()
        compose.onNodeWithContentDescription("Watch progress for ${saved.title}")
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.ProgressBarRangeInfo, ProgressBarRangeInfo(.25f, 0f..1f)))
        compose.onNodeWithContentDescription("Saved artwork for ${saved.title}").assertIsDisplayed()
        compose.onNodeWithText("Resume 15:00").assertIsDisplayed()
        compose.onNodeWithText("Watched").assertDoesNotExist()
        capture()
    }

    @Test fun programmesAtLeastNinetyFivePercentWatchedShowABadgeAndWatchAgain() {
        val saved = item(OfflineStatus.Ready, 3_420_000)
        val state = mutableStateOf(OfflineState(items = listOf(saved)))
        var played: OfflineItem? = null
        compose.setContent { TellyHoTheme {
            OfflineScreen(state.value, { played = it }, {}, {}, {}, {}, {})
        } }

        compose.onNodeWithText("Watched").assertIsDisplayed()
        compose.onNodeWithText("Watch again").performClick()
        assertEquals(saved, played)
        compose.onNodeWithContentDescription("Watch progress for ${saved.title}").assertDoesNotExist()

        compose.runOnIdle { state.value = state.value.copy(items = listOf(saved.copy(position = saved.duration))) }

        compose.onNodeWithText("Watched").assertIsDisplayed()
        compose.onNodeWithText("Watch again").assertIsDisplayed()
    }

    @Test fun clearingWatchedCopiesRequiresConfirmationAndLeavesUnfinishedAndQueuedItemsAlone() {
        val watched = item(OfflineStatus.Ready, 3_600_000)
        val unfinished = item(OfflineStatus.Ready, 900_000).copy(id = "unfinished")
        val queued = item(OfflineStatus.Queued).copy(id = "queued")
        val removed = mutableListOf<String>()
        show(OfflineState(items = listOf(queued, watched, unfinished)), remove = { removed.add(it) })
        compose.onNodeWithText("2h 0m ready").assertIsDisplayed()
        compose.onNodeWithText("45m unwatched", substring = true).assertIsDisplayed()
        compose.onNodeWithText("Clear watched").performClick()
        compose.onNodeWithText("Keep all").performClick()
        assertTrue(removed.isEmpty())
        compose.onNodeWithText("Clear watched").performClick()
        compose.onNodeWithText("Remove watched").performClick()
        assertEquals(listOf(watched.id), removed)
    }

    @Test fun downloadOptionsCanResetProgressWithoutStartingPlayback() {
        val saved = item(OfflineStatus.Ready, 400_000)
        var position: Pair<String, Long>? = null
        var played = false
        compose.setContent { TellyHoTheme {
            OfflineScreen(OfflineState(items = listOf(saved)), { played = true }, {}, {}, {}, {}, {},
                setPosition = { id, at -> position = id to at })
        } }
        compose.onNodeWithContentDescription("Options for ${saved.title}").performClick()
        compose.onNodeWithText("Start again").assertIsDisplayed()
        compose.onNodeWithText("Mark unwatched").performClick()
        assertEquals(saved.id to 0L, position)
        assertFalse(played)
    }

    @Test fun aRestoredQueueHasAStartActionWithoutAnOnlineStream() {
        var started = 0
        show(OfflineState(items = listOf(item(OfflineStatus.Queued)), wifiOnly = true, freeBytes = 2_147_483_648, usedBytes = 52_428_800, streaming = false),
            startDownloads = { started++ })

        compose.onNodeWithText("Start downloads").performClick()

        assertEquals(1, started)
        compose.onNodeWithText("Stop TV & download").assertDoesNotExist()
    }

    @Test fun failedDownloadsCanRetryButCannotBePlayedAsCompleteFiles() {
        var retried = ""
        show(OfflineState(items = listOf(item(OfflineStatus.Failed).copy(error = "The connection was interrupted.")),
            wifiOnly = true, freeBytes = 2_147_483_648, usedBytes = 52_428_800, streaming = false), resume = { retried = it })

        compose.onNodeWithText("Retry").performClick()

        assertEquals("saved-show", retried)
        compose.onNodeWithText("The connection was interrupted.").assertIsDisplayed()
        compose.onNodeWithText("Play offline").assertDoesNotExist()
        compose.onNodeWithText("Ready offline").assertDoesNotExist()
    }

    @Test fun longPressingAFinishedGuideProgrammeOffersDownloadWithoutInterruptingPlayback() {
        val now = System.currentTimeMillis()
        val channel = Channel(id = "one", sourceId = "tv", key = "101", name = "Family TV", epg = "one", catchupDays = 7)
        val programme = Programme("tv", "one", "A past adventure", now - 7_200_000, now - 3_600_000)
        var downloaded: Pair<Channel, Programme>? = null
        var played = false
        compose.setContent { TellyHoTheme { GuideScreen(
            LibraryState(section = Section.Guide, sources = listOf(Source("tv", "Family provider", "xtream")), items = listOf(channel),
                guideStart = programme.start, programmes = mapOf("tv:one" to listOf(programme)), loading = false),
            false, {}, { _, _ -> played = true }, {}, {}, {}, download = { item, show -> downloaded = item to show }
        ) } }

        compose.onNodeWithText(programme.title).performTouchInput { longClick() }
        compose.onNodeWithText("Download for offline").performClick()

        assertEquals(channel to programme, downloaded)
        assertFalse(played)
    }

    @Test fun savedSearchResultsOpenTheOfflineLibraryInsteadOfQueuingDuplicateDownloads() {
        val now = System.currentTimeMillis()
        val channel = Channel(id = "one", sourceId = "tv", key = "101", name = "Family TV", epg = "one", catchupDays = 7)
        val programme = Programme("tv", "one", "A saved adventure", now - 7_200_000, now - 3_600_000)
        var opened = 0
        var downloaded = false
        compose.setContent { TellyHoTheme { SearchScreen(
            LibraryState(section = Section.Search, programmeSearch = true, programmeScope = "catchup", programmeResults = listOf(programme to channel),
                sources = listOf(Source("tv", "Family provider", "xtream")), loading = false),
            {}, { _, _ -> }, {}, { _, _ -> }, { _, _ -> }, {}, download = { _, _ -> downloaded = true },
            downloadedIds = setOf(offlineId(channel, programme)), openOffline = { opened++ }
        ) } }

        compose.onNodeWithText("View download").performClick()

        assertEquals(1, opened)
        assertFalse(downloaded)
        compose.onNodeWithText("Download for offline").assertDoesNotExist()
    }

    @Test fun anOngoingProgrammeExplainsWhyItCannotBeDownloadedYet() {
        val now = System.currentTimeMillis()
        val channel = Channel(id = "one", sourceId = "tv", key = "101", name = "Family TV", epg = "one", catchupDays = 7)
        val programme = Programme("tv", "one", "An adventure still on air", now - 1_800_000, now + 1_800_000)
        var downloaded = false
        compose.setContent { TellyHoTheme { GuideScreen(
            LibraryState(section = Section.Guide, sources = listOf(Source("tv", "Family provider", "xtream")), items = listOf(channel),
                guideStart = programme.start, programmes = mapOf("tv:one" to listOf(programme)), loading = false),
            false, {}, { _, _ -> }, {}, {}, {}, download = { _, _ -> downloaded = true }
        ) } }

        compose.onNodeWithText(programme.title).performTouchInput { longClick() }

        compose.onNodeWithText("Download is available after this programme finishes.").assertIsDisplayed()
        compose.onNodeWithText("Download for offline").assertDoesNotExist()
        compose.onNodeWithText("Watch from start").assertIsDisplayed()
        assertFalse(downloaded)
    }

    @Test
    @Config(qualifiers = "w800dp-h360dp-land-mdpi")
    fun offlineNavigationIsReachableOnAShortLandscapeScreenWhileSettingsStaysVisible() {
        var selected = Section.Home
        compose.setContent { TellyHoTheme { NavigationRail(Section.Home, false) { selected = it } } }

        compose.onNodeWithContentDescription("Offline").performScrollTo().performClick()

        assertEquals(Section.Offline, selected)
        compose.onNodeWithContentDescription("Settings").assertIsDisplayed()
    }

    private fun capture() {
        val file = File("build/previews/offline-phone.png"); file.parentFile?.mkdirs()
        compose.runOnIdle {
            val view = compose.activity.window.decorView
            val bitmap = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
            view.draw(Canvas(bitmap))
            file.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
            bitmap.recycle()
        }
    }
}
