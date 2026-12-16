package app.tellyho.player

import android.app.Application
import android.content.Context
import android.os.SystemClock
import android.view.KeyEvent
import androidx.activity.ComponentActivity
import androidx.compose.runtime.*
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import org.junit.After
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [25], application = TellyHoApplication::class, qualifiers = "w960dp-h540dp-land-television-mdpi")
@OptIn(ExperimentalTestApi::class)
class FireTvFavouriteSetupTest {
    @get:Rule val compose = createAndroidComposeRule<MainActivity>()
    private val library get() = compose.activity.library
    private val editor get() = compose.onNodeWithContentDescription("Favourites editor")

    @After fun clear() = compose.runOnIdle {
        library.repository.store.deleteSource("fixture")
        resetGuidePreferences(compose.activity)
    }

    private fun openEmptyGuide() {
        compose.runOnIdle { resetGuidePreferences(compose.activity); seedGuide(compose.activity) }
        compose.waitUntil(10000) { library.state.value.let { !it.loading && it.items.size == 8 } }
        assertFalse(library.state.value.hasTvFavourites)
        assertFalse(library.state.value.filters.favourites)
        compose.onNodeWithContentDescription("Channel 1 FHD").assertIsFocused()
        fun press(key: Int) = compose.runOnIdle {
            val view = compose.activity.window.decorView
            val time = SystemClock.uptimeMillis()
            view.dispatchKeyEvent(dpadEvent(key, KeyEvent.ACTION_DOWN, time))
            view.dispatchKeyEvent(dpadEvent(key, KeyEvent.ACTION_UP, time, 10))
        }
        press(KeyEvent.KEYCODE_MENU)
        compose.onNodeWithContentDescription("Quick menu").assertIsFocused().assert(hasStateDescription("Favourites"))
        press(KeyEvent.KEYCODE_DPAD_CENTER)
        compose.onNodeWithContentDescription("Quick menu").assertDoesNotExist()
        compose.waitUntil(10000) { compose.onAllNodes(hasStateDescription("Channel 1 FHD")).fetchSemanticsNodes().isNotEmpty() }
        editor.assertIsFocused()
    }

    @Test fun quickMenuOpensTheHighlightedFavouriteAndBackCancelsOnlyTheCurrentMove() {
        compose.runOnIdle { resetGuidePreferences(compose.activity); seedGuide(compose.activity) }
        compose.waitUntil(10000) { library.state.value.items.size == 8 }
        compose.runOnIdle {
            library.state.value.items.take(4).forEach { library.repository.store.toggleFavourite(it) }
            library.filter { it.copy(favourites = true) }
        }
        compose.waitUntil(10000) { library.state.value.items.size == 4 && library.state.value.filters.favourites }
        compose.onNodeWithContentDescription("Channel 1 FHD").assertIsFocused().performKeyInput { pressKey(Key.DirectionDown) }
        compose.onNodeWithContentDescription("Channel 2 FHD").assertIsFocused().performKeyInput { pressKey(Key.Menu) }
        val menu = compose.onNodeWithContentDescription("Quick menu")
        menu.assertIsFocused().performKeyInput { pressKey(Key.DirectionDown) }
        menu.assert(hasStateDescription("Set up favourites")).performKeyInput { pressKey(Key.DirectionRight) }
        menu.assert(hasStateDescription("Reorder favourites")).performKeyInput { pressKey(Key.DirectionCenter) }
        val order = compose.onNodeWithContentDescription("Favourite order")
        compose.waitUntil(10000) { compose.onAllNodesWithContentDescription("Favourite order").fetchSemanticsNodes().isNotEmpty() }
        order.assertIsFocused().assert(hasStateDescription("Channel 2 FHD")).performKeyInput { pressKey(Key.DirectionCenter) }
        order.performKeyInput { pressKey(Key.DirectionUp) }
        compose.onNodeWithText("Back  Cancel move").assertIsDisplayed()
        order.performKeyInput { pressKey(Key.Back) }
        order.assertIsFocused().assert(hasStateDescription("Channel 2 FHD"))
        assertEquals(listOf("channel-1", "channel-2", "channel-3", "channel-4"), library.repository.store.favourites().map { it.itemId })

        order.performKeyInput { pressKey(Key.DirectionCenter) }
        order.performKeyInput { pressKey(Key.DirectionDown) }
        order.performKeyInput { pressKey(Key.DirectionCenter) }
        compose.waitUntil(10000) { library.state.value.items.getOrNull(2)?.id == "channel-2" }
        compose.onNodeWithText("Order saved").assertIsDisplayed()
        order.performKeyInput { pressKey(Key.Back) }
        order.assertDoesNotExist()
        compose.onNodeWithContentDescription("Channel 2 FHD").assertIsFocused()
        assertEquals(listOf("channel-1", "channel-3", "channel-2", "channel-4"), library.repository.store.favourites().map { it.itemId })
        assertNull(compose.activity.playback.state.value.playing)
    }

    @Test fun selectAcrossGroupsThenViewFavouritesKeepsTheChosenOrderAndNeverTunes() {
        openEmptyGuide()
        editor.performKeyInput { pressKey(Key.DirectionCenter) }
        compose.onNodeWithText("1 selected").assertIsDisplayed()
        editor.performKeyInput { pressKey(Key.DirectionLeft) }
        editor.assert(hasStateDescription("All channels")).performKeyInput { pressKey(Key.DirectionDown) }
        editor.assert(hasStateDescription("Entertainment")).performKeyInput { pressKey(Key.DirectionDown) }
        editor.assert(hasStateDescription("Sports")).performKeyInput { pressKey(Key.DirectionRight) }
        editor.assert(hasStateDescription("Channel 7 FHD")).performKeyInput { pressKey(Key.DirectionCenter) }
        compose.onNodeWithText("2 selected").assertIsDisplayed()
        editor.performKeyInput { pressKey(Key.DirectionRight) }
        editor.assert(hasStateDescription("View favourites")).performKeyInput { pressKey(Key.DirectionCenter) }
        compose.waitUntil(10000) { library.state.value.items.size == 2 && library.state.value.filters.favourites }
        assertEquals(listOf("channel-1", "channel-7"), library.state.value.items.map { it.id })
        compose.onNodeWithContentDescription("Channel 1 FHD").assertIsFocused()
        assertNull(compose.activity.playback.state.value.playing)
        assertTrue(library.guideDefaults().favourites)
    }

    @Test fun selectingDoesNotTuneAndBackSavesWithoutSwitchingGuideFilters() {
        openEmptyGuide()
        editor.performKeyInput { pressKey(Key.DirectionDown) }
        editor.performKeyInput { pressKey(Key.DirectionCenter) }
        compose.onNodeWithText("1 selected").assertIsDisplayed()
        editor.performKeyInput { pressKey(Key.Back) }
        compose.waitUntil(10000) { library.state.value.favourites.size == 1 }
        assertEquals("channel-2", library.state.value.favourites.first().itemId)
        assertFalse(library.guideDefaults().favourites)
        assertEquals(8, library.state.value.items.size)
        compose.onNodeWithContentDescription("Channel 1 FHD").assertIsFocused()
        assertNull(compose.activity.playback.state.value.playing)
    }

    @Test fun settingsReordersFavouritesFromTheHeaderAndFromTheSelectedChannel() {
        compose.runOnIdle {
            resetGuidePreferences(compose.activity)
            seedGuide(compose.activity).take(4).forEach { library.repository.store.toggleFavourite(it) }
            library.navigate(Section.Settings)
        }
        compose.waitUntil(10000) { library.state.value.let { it.section == Section.Settings && !it.loading && it.favourites.size == 4 } }
        compose.onNodeWithText("Favourites").performSemanticsAction(SemanticsActions.RequestFocus)
            .performKeyInput { pressKey(Key.DirectionCenter) }
        compose.onNodeWithContentDescription("Move Channel 2 FHD up").assertDoesNotExist()
        compose.onNodeWithContentDescription("Move Channel 2 FHD down").assertDoesNotExist()
        compose.onNodeWithText("Set up favourites").performSemanticsAction(SemanticsActions.RequestFocus)
            .performKeyInput { pressKey(Key.DirectionRight) }
        compose.onNodeWithText("Reorder favourites").assertIsFocused().performKeyInput { pressKey(Key.DirectionCenter) }
        val order = compose.onNodeWithContentDescription("Favourite order")
        fun waitForChannel(name: String) {
            compose.waitUntil(10000) { compose.onAllNodes(hasStateDescription(name)).fetchSemanticsNodes().isNotEmpty() }
            order.assertIsFocused().assert(hasStateDescription(name))
        }
        waitForChannel("Channel 1 FHD")
        order.performKeyInput { pressKey(Key.Back) }
        order.assertDoesNotExist()
        compose.onNodeWithContentDescription("Reorder Channel 2 FHD").performSemanticsAction(SemanticsActions.RequestFocus)
            .performKeyInput { pressKey(Key.DirectionCenter) }
        waitForChannel("Channel 2 FHD")
        order.performKeyInput { pressKey(Key.DirectionCenter) }
        order.performKeyInput { pressKey(Key.DirectionUp) }
        order.performKeyInput { pressKey(Key.DirectionCenter) }
        compose.waitUntil(10000) { library.state.value.favourites.firstOrNull()?.itemId == "channel-2" }
        order.performKeyInput { pressKey(Key.Back) }
        order.assertDoesNotExist()
        compose.onNodeWithText("Favourites").assertIsSelected()
        assertEquals(listOf("channel-2", "channel-1", "channel-3", "channel-4"), library.repository.store.favourites().map { it.itemId })
        assertNull(compose.activity.playback.state.value.playing)
    }

    @Test fun setupFromSettingsCanPinAGroupAndOpenTheSavedGuideWithPlayPause() {
        compose.runOnIdle {
            resetGuidePreferences(compose.activity)
            seedGuide(compose.activity)
            library.navigate(Section.Settings)
        }
        compose.waitUntil(10000) { library.state.value.section == Section.Settings && !library.state.value.loading }
        fun choose(label: String) = compose.onNodeWithText(label).performSemanticsAction(SemanticsActions.RequestFocus)
            .performKeyInput { pressKey(Key.DirectionCenter) }
        choose("Favourites")
        compose.onNodeWithText("Reorder favourites").assertDoesNotExist()
        choose("Set up favourites")
        compose.waitUntil(10000) { compose.onAllNodes(hasStateDescription("Channel 1 FHD")).fetchSemanticsNodes().isNotEmpty() }
        editor.assertIsFocused().performKeyInput { pressKey(Key.DirectionLeft) }
        editor.performKeyInput { pressKey(Key.DirectionDown) }
        editor.assert(hasStateDescription("Entertainment")).performKeyInput { pressKey(Key.DirectionCenter, 850L) }
        editor.assert(hasStateDescription("Entertainment"))
        assertEquals(listOf("Entertainment"), FireTvGroups.load(library.guidePreferences, "").pinned)
        editor.performKeyInput { pressKey(Key.DirectionRight) }
        editor.performKeyInput { pressKey(Key.DirectionDown) }
        editor.performKeyInput { pressKey(Key.DirectionCenter) }
        editor.performKeyInput { pressKey(Key.MediaPlayPause) }
        compose.waitUntil(10000) { library.state.value.section == Section.Guide && library.state.value.items.size == 1 }
        compose.onNodeWithContentDescription("Channel 2 FHD").assertIsFocused()
        assertNull(compose.activity.playback.state.value.playing)
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class, qualifiers = "w960dp-h540dp-land-television-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@OptIn(ExperimentalTestApi::class)
class FireTvFavouritePickerTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test fun filtersStayAccessibleFromDeepInAGroupAndSearchingNeverClearsPicks() {
        val shortcuts = FireTvGroups.load(compose.activity.getSharedPreferences("setup", Context.MODE_PRIVATE), "")
            .toggle("UK · Entertainment").visit("Documentaries")
        val titles = listOf("North Star HD", "Pacific Sport FHD", "Vista FHD", "World Report HD", "Arc Cinema FHD",
            "Wild Planet FHD", "Signal Music", "The Workshop", "Orbit", "The Arts", "Garden Life", "Metro Arena")
        val groups = listOf("UK · Entertainment", "Documentaries", "International", "Local television", "Sport",
            "Family & kids", "Music", "Culture", "Lifestyle", "News")
        val stations = FireTvStations((1..120).map { i ->
            FireTvStation("id$i", titles[(i-1) % titles.size], groups[(i-1) / 12], "tv", "", if (i % 3 == 1) 0 else 5)
        }, emptyMap())
        val saved = mutableStateMapOf("id1" to true)
        compose.setContent {
            val input = LocalInputModeManager.current
            SideEffect { input.requestInputMode(InputMode.Keyboard) }
            TellyHoTheme {
                FireTvStationPicker(stations, shortcuts, emptyList(), "id2", Filters(favourites = false), saved,
                    saving = false, toggle = { saved[it] = true }, finish = { fail("Unexpected save") })
            }
        }
        fun press(key: Key) = compose.onNodeWithContentDescription("Favourites editor").performKeyInput { pressKey(key) }
        compose.waitUntil(10000) { compose.onAllNodes(hasStateDescription("Pacific Sport FHD")).fetchSemanticsNodes().isNotEmpty() }
        press(Key.DirectionCenter)
        compose.onNodeWithText("2 selected").assertIsDisplayed()
        compose.runOnIdle {
            val view = compose.activity.window.decorView
            val picture = android.graphics.Bitmap.createBitmap(view.width, view.height, android.graphics.Bitmap.Config.ARGB_8888)
            view.draw(android.graphics.Canvas(picture))
            val file = java.io.File("build/previews/fire-tv-favourites.png")
            file.parentFile?.mkdirs()
            file.outputStream().use { picture.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }
            picture.recycle()
        }
        repeat(19) { press(Key.DirectionDown) }
        press(Key.Menu)
        compose.onNodeWithContentDescription("Favourites editor").assert(hasStateDescription("Search groups or channels"))
        press(Key.DirectionRight)
        press(Key.DirectionCenter)
        compose.waitUntil(10000) { compose.onAllNodesWithText("80").fetchSemanticsNodes().isNotEmpty() }
        press(Key.DirectionRight)
        press(Key.DirectionCenter)
        compose.waitUntil(10000) { compose.onAllNodesWithText("40").fetchSemanticsNodes().isNotEmpty() }
        press(Key.DirectionLeft)
        press(Key.DirectionLeft)
        press(Key.DirectionCenter)
        val search = compose.onNode(hasSetTextAction())
        search.assertIsFocused().performTextInput("World")
        compose.waitUntil(10000) { compose.onAllNodesWithText("No matches. Change your search or filters above.").fetchSemanticsNodes().isNotEmpty() }
        search.performKeyInput { pressKey(Key.Menu) }
        compose.waitUntil(10000) { compose.onAllNodesWithText("40").fetchSemanticsNodes().isNotEmpty() }
        search.performTextInput("Pacific")
        search.performImeAction()
        compose.waitUntil(10000) { compose.onAllNodes(hasStateDescription("Pacific Sport FHD")).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithContentDescription("Favourites editor").assertIsFocused()
        compose.onNodeWithText("2 selected").assertIsDisplayed()
        assertEquals(setOf("id1", "id2"), saved.keys)
    }
}
