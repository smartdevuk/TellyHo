package app.tellyho.player

import android.os.SystemClock
import android.view.KeyEvent
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [25], application = TellyHoApplication::class, qualifiers = "w960dp-h540dp-land-television-mdpi")
class FireTvGuideSessionTest {
    @get:Rule val compose = createAndroidComposeRule<MainActivity>()
    private val library get() = compose.activity.library

    @Before fun reset() { resetGuidePreferences(compose.activity) }
    @After fun close() = compose.runOnIdle {
        compose.activity.playback.stop()
        library.repository.store.deleteSource("fixture")
        resetGuidePreferences(compose.activity)
    }

    private fun press(key: Int) = compose.runOnIdle {
        val time = SystemClock.uptimeMillis()
        val window = compose.activity.window.decorView
        window.dispatchKeyEvent(dpadEvent(key, KeyEvent.ACTION_DOWN, time))
        window.dispatchKeyEvent(dpadEvent(key, KeyEvent.ACTION_UP, time, 10))
    }

    @Test fun backRevealsTheRailAndRightRestoresTheProgrammeInTheOtherGuide() {
        compose.runOnIdle {
            val channels = seedGuide(compose.activity)
            compose.activity.playback.play(channels.first())
            compose.activity.playback.guide(true)
        }
        compose.waitUntil(10000) { library.state.value.items.size == 6 && compose.activity.playback.state.value.error.isNotBlank() }
        compose.onNodeWithContentDescription("Channel 3 FHD").performSemanticsAction(SemanticsActions.RequestFocus)
        press(KeyEvent.KEYCODE_DPAD_RIGHT)
        compose.onNodeWithText("Programme 3").assertIsFocused()
        val player = compose.runOnIdle { requireNotNull(findPlayer(compose.activity.window.decorView)) }
        press(KeyEvent.KEYCODE_BACK)
        compose.onNodeWithContentDescription("TV guide").assertIsFocused()
        press(KeyEvent.KEYCODE_DPAD_RIGHT)
        compose.onNodeWithText("Programme 3").assertIsFocused()
        press(KeyEvent.KEYCODE_DPAD_DOWN)
        compose.onNodeWithText("Programme 4").assertIsFocused()
        compose.runOnIdle {
            assertSame(player, findPlayer(compose.activity.window.decorView))
            assertEquals("channel-1", compose.activity.playback.state.value.playing?.item?.id)
        }
    }

    @Test fun pagesAppendOnceAndADeepJumpUsesTheBrowserGroup() {
        compose.runOnIdle {
            val store = library.repository.store
            seedGuide(compose.activity)
            val channels = (1..257).map { Channel(id = "id-$it", sourceId = "fixture", key = "item-$it",
                name = "Station $it", order = it, category = if (it < 251) "Music" else "News") }
            store.stage(channels)
            store.commitCatalogue("fixture")
            library.filter { Filters(category = "Music", favourites = false) }
        }
        compose.waitUntil(10000) { library.state.value.items.size == 120 }
        compose.runOnIdle { library.more(); library.more() }
        compose.waitUntil(10000) { library.state.value.items.size == 240 }
        compose.runOnIdle { library.more() }
        compose.waitUntil(10000) { library.state.value.guideEnd }
        assertEquals((1..250).map { "id-$it" }, library.state.value.items.map { it.id })
        compose.runOnIdle { library.openTvGuide(Filters(favourites = false, category = "News"), 5) }
        compose.waitUntil(10000) { library.state.value.items.size == 7 }
        assertEquals((251..257).map { "id-$it" }, library.state.value.items.map { it.id })
        compose.runOnIdle { library.openTvGuide(Filters(favourites = false, category = "Music"), 244) }
        compose.waitUntil(10000) { library.state.value.items.size == 250 }
        assertEquals("id-245", library.state.value.items[244].id)
    }
}
