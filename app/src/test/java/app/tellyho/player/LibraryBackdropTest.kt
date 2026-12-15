package app.tellyho.player

import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import org.junit.After
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = TellyHoApplication::class, qualifiers = "w390dp-h844dp-port-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class LibraryBackdropTest {
    @get:Rule val compose = createAndroidComposeRule<MainActivity>()

    @After fun clean() { compose.runOnIdle { compose.activity.library.repository.store.deleteSource("fixture") } }

    @Test fun switchingFromSeriesToOfflineKeepsPhoneControlsAccessible() {
        compose.runOnIdle {
            seedGuide(compose.activity)
            val store = compose.activity.library.repository.store
            store.stage(listOf("At the Edge", "Out of Town", "Night Skies", "The Last Mile").mapIndexed { i, name ->
                Channel("s$i", "fixture", "series$i", "series", name, year = "2026", genres = "Adventure")
            })
            store.commitCatalogue("fixture", setOf("series"))
        }
        compose.onNodeWithContentDescription("Series").performClick()
        compose.waitUntil(10000) {
            compose.activity.library.state.value.run { section == Section.Series && !loading && items.size == 4 }
        }
        compose.onNodeWithText("Night Skies").assertIsDisplayed()
        compose.onNode(hasSetTextAction()).assertIsDisplayed()
        compose.runOnIdle { captureApp(compose.activity, "telly-ho-series") }

        compose.onNodeWithContentDescription("Offline").performClick()
        compose.waitUntil(10000) {
            compose.activity.library.state.value.run { section == Section.Offline && !loading }
        }
        compose.onNodeWithText("Watch offline").assertIsDisplayed()
        compose.onNodeWithText("Download on Wi-Fi only").assertIsDisplayed()
        compose.runOnIdle { captureApp(compose.activity, "telly-ho-offline") }
    }
}
