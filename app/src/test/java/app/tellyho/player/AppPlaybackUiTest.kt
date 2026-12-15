package app.tellyho.player

import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.View
import android.view.ViewGroup
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.media3.ui.PlayerView
import org.junit.Assert.*
import org.junit.After
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.time.LocalDate
import java.time.ZoneId

internal fun resetGuidePreferences(activity: MainActivity) {
    activity.library.guidePreferences.edit().clear().commit()
}

internal fun seedGuide(activity: MainActivity): List<Channel> {
    val store = activity.library.repository.store
    store.deleteSource("fixture")
    store.writableDatabase.execSQL("INSERT INTO sources(id,name,type,connection) VALUES('fixture','Local test channels','xtream','unavailable-test-connection')")
    val channels = (1..8).map { Channel(id = "channel-$it", sourceId = "fixture", key = "$it", name = "Channel $it FHD", category = if (it <= 6) "Entertainment" else "Sports", epg = "$it", catchupDays = 3, order = it) }
    store.stage(channels); store.commitCatalogue("fixture")
    val hour = System.currentTimeMillis() / 3_600_000 * 3_600_000
    store.stageGuide(channels.map { Programme("fixture", it.epg, "Programme ${it.key}", hour, hour + 3_600_000) }, "fixture")
    store.commitGuide("fixture", "fixture", 3)
    activity.library.navigate(Section.Guide)
    return channels
}

internal fun findPlayer(view: View): PlayerView? {
    if (view is PlayerView) return view
    if (view is ViewGroup) for (index in 0 until view.childCount) { findPlayer(view.getChildAt(index))?.let { return it } }
    return null
}

internal fun captureApp(activity: MainActivity, name: String) {
    val view = activity.window.decorView
    val file = File("build/previews/$name.png"); file.parentFile?.mkdirs()
    val bitmap = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
    view.draw(Canvas(bitmap)); file.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }; bitmap.recycle()
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = TellyHoApplication::class, qualifiers = "w390dp-h844dp-port-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class AppPlaybackUiTest {
    @get:Rule val compose = createAndroidComposeRule<MainActivity>()
    @org.junit.Before fun freshGuide() { resetGuidePreferences(compose.activity) }
    @After fun clearLibrary() { compose.runOnIdle {
        compose.activity.playback.stop()
        compose.activity.library.repository.store.deleteSource("fixture")
        resetGuidePreferences(compose.activity)
    } }

    private fun waitForGuide() { compose.waitUntil(10000) { compose.activity.library.state.value.items.size == 6 && !compose.activity.library.state.value.loading } }
    private fun notificationIntent(action: String, reminder: ProgrammeReminder) {
        org.robolectric.util.ReflectionHelpers.callInstanceMethod<Any?>(compose.activity, "onNewIntent",
            org.robolectric.util.ReflectionHelpers.ClassParameter.from(android.content.Intent::class.java, android.content.Intent().setAction(action).putExtra(ReminderActions.Id, reminder.id)))
    }

    @Test fun aProgrammeReminderLeavesTheCurrentVideoInPlaceAndCanBeDismissed() {
        lateinit var channels: List<Channel>
        compose.runOnIdle { channels = seedGuide(compose.activity) }
        waitForGuide()
        compose.runOnIdle {
            compose.activity.playback.play(Channel(id = "offline", sourceId = "absent", key = "0", name = "Local player preview"))
            compose.activity.playback.guide(true)
        }
        compose.onNodeWithContentDescription("Video player").assertIsDisplayed()
        val video = compose.runOnIdle { findPlayer(compose.activity.window.decorView) }
        compose.runOnIdle {
            val now = System.currentTimeMillis()
            val reminder = compose.activity.library.reminders.save(channels[1], Programme("fixture", "2", "The programme you saved", now + 600_000, now + 4_200_000), now)
            compose.activity.library.reminders.deliver(reminder.id, reminder.notifyAt)
        }
        compose.waitUntil(10000) { compose.onAllNodesWithContentDescription("Programme reminder").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("The programme you saved").assertIsDisplayed()
        compose.onNodeWithText("Programme 4").assertIsDisplayed()
        compose.runOnIdle {
            assertEquals("offline", compose.activity.playback.state.value.playing?.item?.id)
            assertSame(video, findPlayer(compose.activity.window.decorView))
            captureApp(compose.activity, "app-programme-reminder-phone")
        }

        compose.onNodeWithText("Dismiss").performClick()

        compose.waitUntil(10000) { compose.onAllNodesWithContentDescription("Programme reminder").fetchSemanticsNodes().isEmpty() }
        compose.runOnIdle {
            assertEquals("offline", compose.activity.playback.state.value.playing?.item?.id)
            assertSame(video, findPlayer(compose.activity.window.decorView))
        }
    }

    @Test fun openingAReminderNotificationDoesNotPlayUntilItsWatchActionIsChosen() {
        lateinit var channels: List<Channel>
        lateinit var reminder: ProgrammeReminder
        compose.runOnIdle { channels = seedGuide(compose.activity) }
        waitForGuide()
        compose.runOnIdle {
            compose.activity.playback.play(Channel(id = "offline", sourceId = "absent", key = "0", name = "Local player preview"))
            val now = System.currentTimeMillis()
            reminder = compose.activity.library.reminders.save(channels[1], Programme("fixture", "2", "The programme you saved", now + 600_000, now + 4_200_000), now)
            compose.activity.library.reminders.deliver(reminder.id, reminder.notifyAt)
            compose.activity.library.reminders.shown(reminder.id)
        }
        compose.onNodeWithContentDescription("Video player").assertIsDisplayed()
        val video = compose.runOnIdle { findPlayer(compose.activity.window.decorView) }
        compose.runOnIdle { notificationIntent(ReminderActions.Show, reminder) }
        compose.waitUntil(10000) { compose.onAllNodesWithContentDescription("Programme reminder").fetchSemanticsNodes().isNotEmpty() }
        compose.runOnIdle {
            assertEquals("offline", compose.activity.playback.state.value.playing?.item?.id)
            assertSame(video, findPlayer(compose.activity.window.decorView))
            notificationIntent(ReminderActions.Watch, reminder)
        }

        compose.waitUntil(10000) { compose.activity.playback.state.value.playing?.item?.id == "channel-2" }

        compose.runOnIdle {
            assertTrue(compose.activity.library.repository.store.reminder(reminder.id)!!.dismissed)
            assertSame(video, findPlayer(compose.activity.window.decorView))
        }
    }

    @Test fun guideWithoutFavouritesOpensTheFirstGroupAndUsesThePhoneHeight() {
        compose.runOnIdle { seedGuide(compose.activity) }

        waitForGuide()

        compose.onNodeWithText("Programme 5").assertIsDisplayed()
        val grid = compose.onNodeWithContentDescription("TV guide grid").fetchSemanticsNode().boundsInRoot
        assertTrue("The guide should use most of the phone height: $grid", grid.height > 500)
        compose.runOnIdle {
            assertEquals("Entertainment", compose.activity.library.state.value.filters.category)
            assertFalse(compose.activity.library.state.value.filters.favourites)
            assertNull(findPlayer(compose.activity.window.decorView))
            captureApp(compose.activity, "app-guide-phone")
        }
    }

    @Test fun guideCanOpenSavedListingsMoreThanAWeekAhead() {
        val future = System.currentTimeMillis() / 3_600_000 * 3_600_000 + 14 * 86_400_000L
        compose.runOnIdle {
            val channel = seedGuide(compose.activity).first()
            val store = compose.activity.library.repository.store
            store.stageGuide(listOf(Programme(channel.sourceId, channel.epg, "Fortnight preview", future, future + 3_600_000)), "later")
            store.commitGuide(channel.sourceId, "later", 3)
        }
        waitForGuide()

        compose.runOnIdle { compose.activity.library.guideTime(future) }

        compose.waitUntil(10000) { compose.activity.library.state.value.programmes.values.flatten().any { it.title == "Fortnight preview" } }
        compose.onNodeWithText("Fortnight preview").assertIsDisplayed()
    }

    @Test fun scrollingTheTimelineKeepsOpeningLaterAndEarlierGuideDays() {
        val firstDay = LocalDate.of(2035, 2, 10).atStartOfDay(ZoneId.systemDefault())
        val secondMorning = firstDay.plusDays(2).plusHours(11).plusMinutes(20).toInstant().toEpochMilli()
        val firstAfternoon = firstDay.plusMinutes(12 * 60 + 10L).toInstant().toEpochMilli()
        compose.runOnIdle {
            val channel = seedGuide(compose.activity).first()
            val store = compose.activity.library.repository.store
            store.stageGuide(listOf(
                Programme(channel.sourceId, channel.epg, "Second morning listing", secondMorning, secondMorning + 2_400_000),
                Programme(channel.sourceId, channel.epg, "First afternoon listing", firstAfternoon, firstAfternoon + 3_600_000)
            ), "several-days")
            store.commitGuide(channel.sourceId, "several-days", 3)
            compose.activity.library.guideTime(firstDay.plusHours(23).plusMinutes(55).toInstant().toEpochMilli())
        }
        waitForGuide()
        val timeline = compose.onNodeWithContentDescription("Guide timeline")
        val initialAnchor = compose.activity.library.state.value.guideAnchor
        timeline.performTouchInput { swipeLeft(durationMillis = 550) }
        compose.waitUntil(10000) { compose.activity.library.state.value.guideStart >= firstDay.plusDays(1).toInstant().toEpochMilli() }
        assertEquals(initialAnchor, compose.activity.library.state.value.guideAnchor)

        fun scrollToTime(time: Long) {
            val anchor = compose.activity.library.state.value.guideAnchor
            val offset = timeline.fetchSemanticsNode().config[SemanticsProperties.HorizontalScrollAxisRange].value()
            val target = (time - anchor) / 60_000f * 2.5f
            timeline.performSemanticsAction(SemanticsActions.ScrollBy) { scroll -> scroll(target - offset, 0f) }
            compose.waitUntil(10000) { kotlin.math.abs(compose.activity.library.state.value.guideStart - time) < 60_000L }
        }
        scrollToTime(secondMorning)
        compose.waitUntil(10000) { compose.activity.library.state.value.let { state -> state.guideListings(state.items.first()).any { it.title == "Second morning listing" } } }
        compose.onNodeWithText("Second morning listing").assertIsDisplayed()
        assertEquals(initialAnchor, compose.activity.library.state.value.guideAnchor)

        scrollToTime(firstAfternoon)
        compose.waitUntil(10000) { compose.activity.library.state.value.let { state -> state.guideListings(state.items.first()).any { it.title == "First afternoon listing" } } }
        compose.onNodeWithText("First afternoon listing").assertIsDisplayed()

        timeline.performSemanticsAction(SemanticsActions.ScrollBy) { scroll -> scroll(-50_000f, 0f) }
        compose.waitUntil(10000) { compose.activity.library.state.value.guideAnchor < initialAnchor }
        timeline.performSemanticsAction(SemanticsActions.ScrollBy) { scroll -> scroll(50_000f, 0f) }
        compose.waitUntil(10000) { compose.activity.library.state.value.guideAnchor > initialAnchor }
    }

    @Test fun explicitlyChoosingAllChannelsSurvivesAddingAFavouriteAndReopeningTheGuide() {
        lateinit var channels: List<Channel>
        compose.runOnIdle { channels = seedGuide(compose.activity) }
        waitForGuide()

        compose.runOnIdle { compose.activity.library.filter { it.copy(favourites = false, category = "") } }
        compose.waitUntil(10000) { compose.activity.library.state.value.items.size == 8 }
        compose.runOnIdle {
            val library = compose.activity.library
            library.repository.store.toggleFavourite(channels[4])
            library.navigate(Section.Home); library.navigate(Section.Guide)
        }

        compose.waitUntil(10000) { compose.activity.library.state.value.items.size == 8 }
        compose.onNodeWithText("Favourites").assertIsOff().performClick()
        compose.waitUntil(10000) { compose.activity.library.state.value.items.size == 1 }
        compose.runOnIdle {
            assertTrue(compose.activity.library.state.value.filters.favourites)
            assertEquals("channel-5", compose.activity.library.state.value.items.single().id)
        }
    }

    @Test fun fullscreenFirstTapShowsControlsThenAnotherTapOrDoubleTapOpensTheSamePinnedPlayer() {
        compose.runOnIdle { seedGuide(compose.activity) }
        waitForGuide()
        compose.runOnIdle {
            // An absent provider exercises the player UI without opening any IPTV stream.
            compose.activity.playback.play(Channel(id = "offline", sourceId = "absent", key = "0", name = "Local player preview"))
        }
        compose.waitUntil(10000) { compose.onAllNodesWithContentDescription("Video player").fetchSemanticsNodes().isNotEmpty() }
        compose.waitUntil(10000) { compose.activity.playback.state.value.error.isNotBlank() }
        val video = findPlayer(compose.activity.window.decorView)
        assertNotNull(video)
        compose.onNodeWithContentDescription("Main navigation").assertDoesNotExist()
        assertTrue(compose.onNodeWithContentDescription("Video player").fetchSemanticsNode().boundsInRoot.width >= 389)

        compose.onNodeWithContentDescription("Video player").performTouchInput { click(Offset(width * .2f, height * .35f)) }
        compose.mainClock.advanceTimeBy(400)
        compose.runOnIdle {
            assertFalse(compose.activity.playback.state.value.guide)
            assertSame(video, findPlayer(compose.activity.window.decorView))
        }
        assertTrue(compose.onNodeWithContentDescription("Video player").fetchSemanticsNode().boundsInRoot.width >= 389)

        compose.onNodeWithContentDescription("Video player").performTouchInput { click(Offset(width * .2f, height * .35f)) }
        compose.waitUntil(10000) { compose.activity.playback.state.value.guide }

        compose.onNodeWithText("Programme 4").assertIsDisplayed()
        assertTrue(compose.onNodeWithContentDescription("Video player").fetchSemanticsNode().boundsInRoot.width < 220)
        compose.runOnIdle { assertSame(video, findPlayer(compose.activity.window.decorView)); captureApp(compose.activity, "app-playing-guide-phone") }

        compose.onNodeWithText("Programme 2").performClick()
        compose.waitUntil(10000) { compose.activity.playback.state.value.playing?.item?.id == "channel-2" }
        compose.runOnIdle { assertTrue(compose.activity.playback.state.value.guide); assertSame(video, findPlayer(compose.activity.window.decorView)) }
        compose.onNodeWithContentDescription("Video player").performTouchInput { doubleClick(Offset(10f, 60f)) }
        compose.waitUntil(10000) { !compose.activity.playback.state.value.guide }

        compose.onNodeWithContentDescription("TV guide grid").assertDoesNotExist()
        compose.onNodeWithContentDescription("Main navigation").assertDoesNotExist()
        compose.runOnIdle { assertSame(video, findPlayer(compose.activity.window.decorView)) }

        compose.onNodeWithContentDescription("Video player").performTouchInput { doubleClick(Offset(width * .2f, height * .35f)) }
        compose.waitUntil(10000) { compose.activity.playback.state.value.guide }
        compose.runOnIdle { assertSame(video, findPlayer(compose.activity.window.decorView)) }
        compose.onNodeWithContentDescription("Video player").performTouchInput { doubleClick(Offset(10f, 60f)) }
        compose.waitUntil(10000) { !compose.activity.playback.state.value.guide }

        compose.onNodeWithContentDescription("Video player").performTouchInput { click(Offset(width * .2f, height * .35f)) }
        compose.mainClock.advanceTimeBy(400)
        compose.runOnIdle { assertFalse(compose.activity.playback.state.value.guide) }
    }

    @Test fun pictureInPictureShowsOnlyTheVideoAndRestoresTheOpenGuideOnReturn() {
        compose.runOnIdle { seedGuide(compose.activity) }
        waitForGuide()
        compose.runOnIdle {
            compose.activity.playback.play(Channel(id = "offline", sourceId = "absent", key = "0", name = "Local player preview"))
            compose.activity.playback.guide(true)
        }
        compose.onNodeWithContentDescription("TV guide grid").assertExists()
        val video = findPlayer(compose.activity.window.decorView)
        assertNotNull(video)

        compose.runOnIdle { compose.activity.onPictureInPictureModeChanged(true, Configuration()) }

        compose.onNodeWithContentDescription("TV guide grid").assertDoesNotExist()
        compose.onNodeWithContentDescription("Video player").assertDoesNotExist()
        compose.onNodeWithContentDescription("Main navigation").assertDoesNotExist()
        compose.runOnIdle { assertSame(video, findPlayer(compose.activity.window.decorView)) }

        compose.runOnIdle { compose.activity.onPictureInPictureModeChanged(false, Configuration()) }

        compose.onNodeWithContentDescription("TV guide grid").assertIsDisplayed()
        compose.runOnIdle { assertSame(video, findPlayer(compose.activity.window.decorView)) }
    }

    @Test fun doubleTappingInlineVideoHidesNavigationAndFillsTheScreen() {
        compose.runOnIdle {
            seedGuide(compose.activity)
            compose.activity.playback.play(Channel(id = "offline", sourceId = "absent", key = "0", name = "Local player preview"))
            compose.activity.playback.fullscreen(false)
        }
        waitForGuide()
        compose.onNodeWithContentDescription("Main navigation").assertIsDisplayed()

        compose.onNodeWithContentDescription("Video player").performTouchInput { doubleClick(Offset(10f, 60f)) }

        compose.onNodeWithContentDescription("Main navigation").assertDoesNotExist()
        assertTrue(compose.onNodeWithContentDescription("Video player").fetchSemanticsNode().boundsInRoot.width >= 389)
    }

    @Test fun backFromTheFullscreenGuideRestoresMenusThenHandsBackToAndroid() {
        compose.runOnIdle { seedGuide(compose.activity) }
        waitForGuide()
        compose.runOnIdle {
            compose.activity.playback.play(Channel(id = "offline", sourceId = "absent", key = "0", name = "Local player preview"))
            compose.activity.playback.guide(true)
        }
        compose.onNodeWithContentDescription("Video player").assertIsDisplayed()
        val video = compose.runOnIdle { findPlayer(compose.activity.window.decorView) }
        assertNotNull(video)

        compose.runOnIdle { compose.activity.onBackPressedDispatcher.onBackPressed() }

        compose.onNodeWithContentDescription("Main navigation").assertIsDisplayed()
        compose.onNodeWithContentDescription("TV guide grid").assertIsDisplayed()
        compose.runOnIdle {
            assertSame(video, findPlayer(compose.activity.window.decorView))
            assertEquals(Section.Guide, compose.activity.library.state.value.section)
            assertFalse(compose.activity.onBackPressedDispatcher.hasEnabledCallbacks())
        }

        compose.runOnIdle {
            compose.activity.onBackPressedDispatcher.onBackPressed()
            assertTrue("The second Back should leave through Android", compose.activity.isFinishing || org.robolectric.Shadows.shadowOf(compose.activity).isTaskMovedToBack)
        }
    }

    @Test fun showMenuRestoresNavigationAndChoosingAnotherSectionRestoresInAppBack() {
        compose.runOnIdle { seedGuide(compose.activity) }
        waitForGuide()
        compose.runOnIdle {
            compose.activity.playback.play(Channel(id = "offline", sourceId = "absent", key = "0", name = "Local player preview"))
            compose.activity.playback.guide(true)
        }

        compose.onNodeWithText("Show menu").performClick()

        compose.onNodeWithContentDescription("Main navigation").assertIsDisplayed()
        compose.runOnIdle { assertFalse(compose.activity.onBackPressedDispatcher.hasEnabledCallbacks()) }

        compose.onNodeWithContentDescription("Films").performClick()

        compose.runOnIdle { assertTrue(compose.activity.onBackPressedDispatcher.hasEnabledCallbacks()) }
    }

    @Test fun theLabelledFullscreenButtonExpandsVideoWithoutRecreatingIt() {
        compose.runOnIdle { seedGuide(compose.activity) }
        waitForGuide()
        compose.runOnIdle {
            compose.activity.playback.play(Channel(id = "offline", sourceId = "absent", key = "0", name = "Local player preview"))
            compose.activity.playback.guide(true)
        }
        compose.onNodeWithText("Full screen").assertIsDisplayed()
        compose.onNodeWithText("Show menu").assertIsDisplayed()
        val video = compose.runOnIdle { findPlayer(compose.activity.window.decorView) }
        assertNotNull(video)

        compose.onNodeWithText("Full screen").performClick()

        compose.onNodeWithContentDescription("TV guide grid").assertDoesNotExist()
        compose.onNodeWithContentDescription("Main navigation").assertDoesNotExist()
        compose.runOnIdle { assertSame(video, findPlayer(compose.activity.window.decorView)); assertTrue(compose.activity.playback.state.value.fullscreen) }
    }

    @Test fun longPressingAChannelTogglesItsFavouriteAndShowsABriefConfirmationWithoutAQuestion() {
        compose.runOnIdle { seedGuide(compose.activity) }
        waitForGuide()

        compose.onNodeWithContentDescription("Channel 1 FHD").performTouchInput { longClick() }
        compose.waitUntil(10000) { compose.activity.library.state.value.items.firstOrNull()?.favourite == true }

        compose.onNodeWithText("Channel 1 FHD added to favourites").assertIsDisplayed()
        compose.onNodeWithContentDescription("Channel 1 FHD").assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "Favourite"))
        compose.onNodeWithText("Add favourite").assertDoesNotExist()
        compose.runOnIdle { assertNull(compose.activity.playback.state.value.playing) }

        compose.onNodeWithContentDescription("Channel 1 FHD").performTouchInput { longClick() }
        compose.waitUntil(10000) { compose.activity.library.state.value.favourites.isEmpty() }

        compose.onNodeWithText("Channel 1 FHD removed from favourites").assertIsDisplayed()
        compose.onNodeWithContentDescription("Channel 1 FHD").assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "Not a favourite"))
        compose.onNodeWithText("Remove favourite").assertDoesNotExist()

        compose.mainClock.advanceTimeBy(2300)
        compose.onNodeWithText("Channel 1 FHD removed from favourites").assertDoesNotExist()
    }
}
