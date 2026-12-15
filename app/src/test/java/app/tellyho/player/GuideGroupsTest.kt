package app.tellyho.player

import android.graphics.Bitmap
import android.graphics.Canvas
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.lifecycle.ViewModelProvider
import org.junit.After
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowDialog
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = TellyHoApplication::class, qualifiers = "w390dp-h844dp-port-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class GuideGroupsTest {
    @get:Rule val compose = createAndroidComposeRule<MainActivity>()
    @org.junit.Before fun freshGuide() { resetGuidePreferences(compose.activity) }

    @After fun clear() {
        compose.runOnIdle {
            val store = compose.activity.library.repository.store
            store.collections(includeChannels = false).filter { it.name == "Family" }.forEach { store.deleteCollection(it.id) }
            store.deleteSource("fixture")
            resetGuidePreferences(compose.activity)
        }
    }

    private fun openGuide() {
        compose.runOnIdle {
            val channels = seedGuide(compose.activity)
            val store = compose.activity.library.repository.store
            compose.activity.library.navigate(Section.Home)
            val items = channels.mapIndexed { i, channel ->
                channel.copy(category = when {
                    i < 4 -> "Drama"
                    i < 6 -> "UK | Entertainment"
                    else -> "UK | Sports"
                }, catchupDays = if (i % 2 == 0) 3 else 0)
            } + (1..60).map { Channel("other-$it", "fixture", "other-$it", name = "News $it", category = "News $it") }
            store.stage(items)
            store.commitCatalogue("fixture")
            store.toggleFavourite(items.first())
            store.saveCollection("Family", listOf(items[7], items[1]))
            compose.activity.library.navigate(Section.Guide)
        }
        waitForChannels(1)
    }

    private fun waitForChannels(count: Int) {
        try {
            compose.waitUntil(10000) { compose.activity.library.state.value.run { !loading && items.size == count } }
        } catch (timeout: ComposeTimeoutException) {
            val state = compose.activity.library.state.value
            throw AssertionError("Expected $count channels, got ${state.items.size} for ${state.filters}", timeout)
        }
    }

    private fun captureGroups() {
        compose.runOnIdle {
            val view = ShadowDialog.getLatestDialog().window!!.decorView
            val file = File("build/previews/telly-ho-groups.png")
            file.parentFile?.mkdirs()
            val bitmap = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
            view.draw(Canvas(bitmap))
            file.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
            bitmap.recycle()
        }
    }

    @Test fun combineMatchingGroupsAndReturnToThemAfterLookingAtFavourites() {
        openGuide()
        compose.onNodeWithText("All channels").assertDoesNotExist()
        compose.onNodeWithText("Favourites").assertIsOn()
        compose.runOnIdle { captureApp(compose.activity, "telly-ho-guide-favourites") }
        compose.onNodeWithContentDescription("Choose groups").performClick()
        compose.onNodeWithText("Select multiple").performClick()
        compose.onNode(hasSetTextAction()).performTextInput("uK")
        compose.onNodeWithText("UK | Sports").assertIsDisplayed()
        compose.onNodeWithText("Drama").assertDoesNotExist()
        compose.onNodeWithText("Select results").performClick()
        compose.onNodeWithText("UK | Entertainment").assertIsOn()
        compose.onNodeWithContentDescription("Clear filter").performClick()
        captureGroups()
        compose.onNodeWithText("Selected (2)").performClick()
        compose.onNodeWithText("UK | Sports").assertIsOn()
        compose.onNodeWithText("Drama").assertDoesNotExist()
        compose.onNodeWithText("Show 2 groups").performClick()
        waitForChannels(4)
        compose.onNodeWithText("Favourites").assertIsOff()
        compose.onNodeWithText("Catch-up").performClick()
        waitForChannels(2)
        compose.runOnIdle {
            assertEquals(listOf("channel-5", "channel-7"), compose.activity.library.state.value.items.map { it.id })
        }

        compose.onNodeWithText("Favourites").performClick()
        waitForChannels(1)
        compose.runOnIdle {
            assertEquals("channel-1", compose.activity.library.state.value.items.single().id)
            compose.activity.library.navigate(Section.Home)
            compose.activity.library.navigate(Section.Guide)
        }
        waitForChannels(1)
        compose.onNodeWithText("Favourites").assertIsOn()
        compose.onNodeWithText("Catch-up").assertIsOn()
        compose.onNodeWithText("Favourites").performClick()
        waitForChannels(2)
        compose.onNodeWithText("2 groups").assertIsDisplayed()
        compose.runOnIdle {
            val library = compose.activity.library
            library.navigate(Section.Series)
            library.filter { it.copy(category = "Series category") }
            assertTrue(library.back())
        }
        waitForChannels(2)
        compose.onNodeWithText("Favourites").assertIsOff()
        compose.onNodeWithText("Catch-up").assertIsOn().performClick()
        waitForChannels(4)
        compose.runOnIdle { compose.activity.library.openGuide() }
        waitForChannels(4)
        compose.onNodeWithText("Catch-up").assertIsOff()
        compose.onNodeWithText("2 groups").assertIsDisplayed()
    }

    @Test fun selectedGroupsAppearFirstAndNumberedGroupsAreInReadingOrder() {
        val groups = listOf("News 10", "News 2", "News 1", "Sports")

        val names = sortedGroups(groups, setOf("Sports"))

        assertEquals(listOf("Sports", "News 1", "News 2", "News 10"), names)
    }

    @Test fun aFreshGuideRestoresTheProviderAndTogglesWithoutPersistingSearchOrChannelJumps() {
        openGuide()
        val library = compose.activity.library
        lateinit var reopened: LibraryViewModel
        compose.runOnIdle {
            val channel = library.state.value.items.single()
            library.filter { it.copy(source = "fixture", category = "UK | Sports", favourites = false, catchup = true) }
            library.filter { it.copy(search = "temporary") }
            library.jumpChannel(channel, Programme("fixture", channel.epg, "News", 100, 200))

            reopened = ViewModelProvider(compose.activity)["reopened", LibraryViewModel::class.java]
            reopened.openGuide()
        }
        compose.waitUntil(10000) { compose.waitForIdle(); !reopened.state.value.loading }

        val state = reopened.state.value
        assertEquals("fixture", state.filters.source)
        assertEquals("UK | Sports", state.filters.category)
        assertFalse(state.filters.favourites)
        assertTrue(state.filters.catchup)
        assertEquals("", state.filters.search)
        assertEquals(listOf("channel-7"), state.items.map { it.id })
    }

    @Test fun olderSavedGroupsOpenDirectlyAndSurviveAnEmptyCatalogueDuringImport() {
        val chosen = setOf("UK | Sports", "Drama")
        compose.runOnIdle {
            compose.activity.library.guidePreferences.edit()
                .putStringSet("groups", chosen).apply()
            compose.activity.library.navigate(Section.Guide)
        }
        waitForChannels(0)
        compose.runOnIdle {
            val items = seedGuide(compose.activity)
            val library = compose.activity.library
            val store = library.repository.store
            store.stage(items.mapIndexed { i, channel -> channel.copy(category = if (i == 3) "Drama" else "News") })
            store.commitCatalogue("fixture")
            store.toggleFavourite(items.first())
            library.reload()
        }
        waitForChannels(1)

        compose.onNodeWithText("Favourites").assertIsOff()
        assertEquals(setOf("Drama"), compose.activity.library.state.value.filters.selectedGroups)
        assertEquals("channel-4", compose.activity.library.state.value.items.single().id)
    }

    @Test
    @Config(qualifiers = "w320dp-h650dp-port-mdpi")
    fun aNarrowPhoneCanChooseOneCollectionAndReturnToAllWithoutScrollingTheToolbar() {
        openGuide()
        val groups = compose.onNodeWithContentDescription("Choose groups")
        compose.onNodeWithText("Favourites").assertIsDisplayed()
        compose.onNodeWithText("Catch-up").assertIsDisplayed()
        val bounds = groups.assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        assertTrue(bounds.right <= 320 && bounds.width >= 95)
        compose.runOnIdle { captureApp(compose.activity, "telly-ho-guide-320") }

        groups.performClick()
        compose.onNodeWithText("Family").performClick()
        waitForChannels(2)
        compose.runOnIdle {
            assertEquals(listOf("channel-8", "channel-2"), compose.activity.library.state.value.items.map { it.id })
        }

        groups.performClick()
        compose.onNodeWithText("All groups").performClick()
        waitForChannels(68)
        compose.onNodeWithText("Favourites").assertIsOff()
    }

    @Test fun largeSelectionsCanIncludeNamesWithQuotesAndRefreshesDropOnlyMissingGroups() {
        openGuide()
        val groups = (1..1100).map { "Group '$it'" }.toSet() + setOf("Drama", "UK | Sports")
        val store = compose.activity.library.repository.store

        val channels = store.library("live", groups = groups, catchupOnly = true)
        val retained = Filters(favourites = false, groups = groups)
            .availableGuideGroups(listOf("Drama", "News"), emptyList(), "", true)

        assertEquals(listOf("channel-1", "channel-3", "channel-7"), channels.map { it.id })
        assertEquals(setOf("Drama"), retained.selectedGroups)
    }
}
