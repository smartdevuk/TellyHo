package app.tellyho.player

import android.app.Application
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.SystemClock
import android.view.KeyEvent
import android.view.ViewConfiguration
import androidx.activity.ComponentActivity
import androidx.compose.runtime.SideEffect
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [25], application = Application::class)
class FireTvFavouriteOrderTest {
    @Test fun movingAcrossFilteredRowsPreservesHiddenSlotsAndRefusesToOverwriteAnotherOrder() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val db = "tv-order.db"
        context.deleteDatabase(db)
        val store = LibraryStore(context, TestSecrets(), db)
        try {
            val channels = (1..6).map { number ->
                val source = if (number == 2) "other" else "first"
                Channel(id = "c$number", sourceId = source, key = number.toString(),
                    name = if (number == 4) "Cinema" else "Station $number",
                    catchupDays = if (number == 3) 0 else 7)
            }
            for ((provider, items) in channels.groupBy { it.sourceId }) {
                store.writableDatabase.execSQL("INSERT INTO sources(id,name,type,connection) VALUES(?,'Fixture','xtream','test')",
                    arrayOf(provider))
                store.stage(items)
                store.commitCatalogue(provider)
            }
            channels.forEach { store.toggleFavourite(it) }
            store.writableDatabase.execSQL("UPDATE items SET available=0 WHERE id='c5'")
            val order = store.tvFavouriteOrder(Filters(source = "first", search = "Station", catchup = true))
            assertEquals(listOf(0, 5), order.visible)
            val changed = order.place(1, 0)
            store.orderFavourites(changed.ids, order.ids)
            val expected = listOf("c6", "c2", "c3", "c4", "c5", "c1")
            assertEquals(expected, store.favourites().map { it.itemId })
            assertThrows(IllegalArgumentException::class.java) { store.orderFavourites(order.ids, order.ids) }
            assertEquals(expected, store.favourites().map { it.itemId })
            assertNull(store.favourites()[4].channel)
        } finally {
            store.close()
            context.deleteDatabase(db)
        }
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class, qualifiers = "w960dp-h540dp-land-television-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class FireTvFavouriteReorderTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val list get() = compose.onNodeWithContentDescription("Favourite order")
    private val favourites = (1..60).map { index ->
        val titles = listOf("North Star HD", "Pacific Sport FHD", "Vista FHD", "World Report HD", "Arc Cinema FHD",
            "Wild Planet FHD", "Signal Music", "The Workshop", "Orbit", "The Arts", "Garden Life", "Metro Arena")
        val channel = Channel(id = "c$index", key = "$index", sourceId = "tv", name = titles.getOrNull(index - 1) ?: "Station $index",
            category = "Entertainment", catchupDays = if (index % 3 == 1) 0 else 3)
        Favourite("slot$index", "tv", channel.name, "", channel.key, "", false, index - 1, channel.id, channel)
    }
    private fun show(reload: () -> Unit = { fail("Unexpected reload") }, save: suspend (List<String>, List<String>) -> Unit) {
        val order = FireTvFavouriteOrder(favourites, favourites.indices.toList())
        compose.setContent {
            val input = LocalInputModeManager.current
            SideEffect { input.requestInputMode(InputMode.Keyboard) }
            TellyHoTheme {
                FireTvOrderList(order, "c2", emptyList(), { fail("Unexpected exit") }, reload, save)
            }
        }
        list.assertIsFocused().assert(hasStateDescription("Pacific Sport FHD"))
    }
    private fun press(key: Int, hold: Boolean = false) = compose.runOnIdle {
        val view = compose.activity.window.decorView
        val now = SystemClock.uptimeMillis()
        val duration = if (hold) ViewConfiguration.getLongPressTimeout() + 20L else 1L
        view.dispatchKeyEvent(dpadEvent(key, KeyEvent.ACTION_DOWN, now))
        view.dispatchKeyEvent(dpadEvent(key, KeyEvent.ACTION_UP, now, duration))
    }

    @Test fun pagingMovesThePickedChannelToEitherEndAndSavesOnlyOnSelect() {
        val writes = mutableListOf<List<String>>()
        show { before, after ->
            assertEquals(writes.lastOrNull() ?: favourites.map { it.id }, before)
            writes.add(after)
        }
        press(KeyEvent.KEYCODE_DPAD_CENTER)
        repeat(2) { press(KeyEvent.KEYCODE_DPAD_DOWN) }
        list.assert(hasStateDescription("Pacific Sport FHD"))
        compose.onNodeWithText("4 / 60").assertIsDisplayed()
        compose.runOnIdle {
            val view = compose.activity.window.decorView
            val picture = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
            view.draw(Canvas(picture))
            val file = File("build/previews/fire-tv-reorder.png")
            file.parentFile?.mkdirs()
            file.outputStream().use { picture.compress(Bitmap.CompressFormat.PNG, 100, it) }
            picture.recycle()
        }
        press(KeyEvent.KEYCODE_MEDIA_FAST_FORWARD)
        compose.onNodeWithText("4 / 60").assertDoesNotExist()
        compose.onNodeWithText("60 / 60").assertDoesNotExist()
        press(KeyEvent.KEYCODE_MEDIA_FAST_FORWARD, hold = true)
        compose.onNodeWithText("60 / 60").assertIsDisplayed()
        list.assert(hasStateDescription("Pacific Sport FHD"))
        assertTrue(writes.isEmpty())
        press(KeyEvent.KEYCODE_DPAD_CENTER)
        assertEquals("slot2", writes.single().last())
        assertEquals("slot60", writes.single()[58])
        press(KeyEvent.KEYCODE_DPAD_CENTER)
        press(KeyEvent.KEYCODE_MEDIA_REWIND, hold = true)
        compose.onNodeWithText("1 / 60").assertIsDisplayed()
        press(KeyEvent.KEYCODE_DPAD_CENTER)
        assertEquals(2, writes.size)
        assertEquals("slot2", writes.last().first())
        assertEquals("slot1", writes.last()[1])
        list.assertIsFocused()
    }

    @Test fun aFailedSaveKeepsThePreviousOrderAndOffersReload() {
        var reloaded = false
        show(reload = { reloaded = true }) { _, _ -> throw IllegalArgumentException("Changed slots") }
        press(KeyEvent.KEYCODE_DPAD_CENTER)
        press(KeyEvent.KEYCODE_DPAD_DOWN)
        press(KeyEvent.KEYCODE_DPAD_CENTER)
        compose.onNodeWithText("2 / 60").assertIsDisplayed()
        compose.onNodeWithText("Order saved").assertDoesNotExist()
        compose.onNodeWithText("Select to reload favourites").assertIsDisplayed()
        list.assertIsFocused().assert(hasStateDescription("Pacific Sport FHD"))
        press(KeyEvent.KEYCODE_DPAD_CENTER)
        assertTrue(reloaded)
    }
}
