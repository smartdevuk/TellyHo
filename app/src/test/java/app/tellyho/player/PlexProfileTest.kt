package app.tellyho.player

import android.app.Application
import androidx.activity.ComponentActivity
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

private const val profileHost = "https://10-1-2-3.test.plex.direct:32400"
private val profileList = """{"subscription":1,"users":[
    {"id":1,"uuid":"owner-id","title":"Alex","admin":"1","protected":true},
    {"id":2,"uuid":"home-id","title":"Sam","restricted":true,"protected":1},
    {"id":3,"uuid":"guest","guest":true,"title":"Guest"},
    {"id":4,"uuid":"../invalid","title":"Invalid"}]}"""

private fun authorisedLink(user: String = "1", token: String = "approval", sections: Set<String> = setOf("8")) =
    PlexLink(PlexAccount(user, "Alex", PlexAccess("device", token)),
        PlexServer("server", "Home", listOf(profileHost), PlexAccess("device", "old-server-token")), sections)

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class PlexProfileTest {
    @Test fun aStandaloneAccountConfirmsItsOwnNameWithoutAHomeSwitch() {
        val cloud = PlexCloud("device", PlexTransport { _, _, _, _ -> error("No external requests expected") })
        val account = PlexAccount("42", "Pat", PlexAccess("device", "account"), home = false)
        val profile = cloud.profiles(account).single()
        assertEquals("Pat", profile.name)
        assertSame(account, cloud.selectProfile(account, profile, ""))
    }

    @Test fun refusingAnInvalidPinOrAnUnexpectedAccountNeverOpensTheServer() {
        val approved = authorisedLink().account
        var switches = 0
        val cloud = PlexCloud("device", PlexTransport { url, access, method, _ ->
            when (java.net.URI(url).path) {
                "/api/v2/home/users" -> profileList
                "/api/v2/home/users/home-id/switch" -> {
                    assertEquals("POST", method)
                    assertEquals("approval", access.token)
                    switches++
                    if (url.endsWith("pin=0012")) throw PlexFailure("denied", 403)
                    """{"authToken":"wrong-account"}"""
                }
                "/api/v2/user" -> """{"id":"1","title":"Alex"}"""
                else -> error("Profile was not authorised")
            }.toByteArray()
        })
        val profiles = cloud.profiles(approved)
        assertEquals(listOf("Alex", "Sam"), profiles.map { it.name })
        val sam = profiles.last()
        assertTrue(sam.locked && sam.managed)
        assertThrows(PlexFailure::class.java) { cloud.selectProfile(approved, sam, "") }
        assertEquals(0, switches)
        val denied = assertThrows(PlexFailure::class.java) { cloud.selectProfile(approved, sam, "0012") }
        assertFalse(denied.userMessage.contains("0012"))
        assertEquals(403, denied.status)
        assertThrows(PlexFailure::class.java) { cloud.selectProfile(approved, sam, "1234") }
        assertEquals(2, switches)
    }

    @Test fun onlyAConfirmedUserChangeReplacesLocalProgressAndResetsSync() {
        val context = ApplicationProvider.getApplicationContext<Application>()
        val database = "profile-switch.db"
        context.deleteDatabase(database)
        val store = LibraryStore(context, TestSecrets(), database)
        val repository = LibraryRepository(context, TestSecrets(), store)
        try {
            store.saveSource("iptv", "Channels", "xtream", Connection("https://tv.example", "test", "test"))
            store.saveSource("p", "Home", "plex", authorisedLink().connection())
            val film = Channel("old", "p", "4", "movie", "Family film")
            store.stage(listOf(film))
            store.commitCatalogue("p")
            store.progress(film, 12_000L, 80_000L)
            repository.preferences.edit().putBoolean("syncPlex", true).commit()
            val renewed = authorisedLink(token = "new-token")
            assertEquals("p", repository.plex.changeProfile("p", renewed.connection()))
            assertEquals(12_000L, store.item(film.id)!!.position)
            assertEquals("new-token", PlexLink.read(store.connection("p")).account.access.token)
            assertTrue(repository.preferences.getBoolean("syncPlex", false))
            assertThrows(IllegalArgumentException::class.java) {
                repository.plex.changeProfile("p", authorisedLink("2", sections = emptySet()).connection())
            }
            assertEquals(12_000L, store.item(film.id)!!.position)
            val id = repository.plex.changeProfile("p", authorisedLink("2", "other-token").connection())
            assertNotEquals("p", id)
            assertEquals("2", PlexLink.read(store.connection(id)).account.id)
            assertNull(store.item(film.id))
            assertNull(store.source("p"))
            assertFalse(repository.preferences.getBoolean("syncPlex", false))
            assertEquals("xtream", store.source("iptv")?.type)
        } finally {
            repository.preferences.edit().remove("syncPlex").commit()
            store.close()
            context.deleteDatabase(database)
        }
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = TellyHoApplication::class, qualifiers = "w360dp-h720dp-port-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class PlexProfileUiTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test fun switchingToAPinProtectedUserOnlyLoadsAndSavesThatUsersLibrary() {
        var saved: Connection? = null
        val transport = PlexTransport { url, access, _, _ ->
            when (java.net.URI(url).path) {
                "/api/v2/user" -> when (access.token) {
                    "approval" -> """{"id":1,"title":"Alex","home":true}"""
                    "sam" -> """{"id":2,"title":"Sam","home":true,"restricted":true}"""
                    else -> error("Unexpected profile")
                }
                "/api/v2/home/users" -> profileList
                "/api/v2/home/users/home-id/switch" -> {
                    if (url.endsWith("&pin=1234")) throw PlexFailure("denied", 403)
                    assertTrue(url.endsWith("&pin=0432"))
                    """{"authToken":"sam"}"""
                }
                "/api/v2/resources" -> {
                    assertEquals("sam", access.token)
                    """[{"clientIdentifier":"server","name":"Family","provides":"server","accessToken":"sam-server",
                       "connections":[{"uri":"$profileHost"}]}]"""
                }
                "/identity" -> """{"MediaContainer":{"machineIdentifier":"server"}}"""
                "/library/sections" -> {
                    assertEquals("sam-server", access.token)
                    """{"MediaContainer":{"Directory":[{"key":"3","type":"movie","title":"Films for Sam"}]}}"""
                }
                else -> error("Unexpected request")
            }.toByteArray()
        }
        compose.setContent { TellyHoTheme {
            PlexSignIn({}, { _, _, _, connection, _ -> saved = connection }, existingId = "p",
                existingConnection = authorisedLink().connection(), transport = transport)
        } }
        fun waitFor(label: String) {
            compose.waitUntil(10000) { compose.onAllNodesWithText(label).fetchSemanticsNodes().isNotEmpty() }
        }
        waitFor("Who’s watching?")
        compose.onNodeWithText("Sam").performClick()
        compose.onNodeWithText("Unlock profile").assertIsNotEnabled()
        compose.onNodeWithText("Family").assertDoesNotExist()
        compose.onNode(hasSetTextAction()).performTextInput("1234")
        compose.onNodeWithText("Unlock profile").performClick()
        val rejection = "Plex didn’t accept that PIN. Try again or sign in again."
        waitFor(rejection)
        compose.onNodeWithText("Unlock profile").assertIsNotEnabled()
        compose.onNodeWithText("Family").assertDoesNotExist()
        compose.onNode(hasSetTextAction()).performTextInput("0432")
        compose.onNodeWithText(rejection).assertDoesNotExist()
        compose.onNodeWithText("Unlock profile").performClick()
        waitFor("Family")
        compose.onNodeWithText("Family").performClick()
        waitFor("Films for Sam")
        compose.onNodeWithText("Switch and remove old copies").performScrollTo().performClick()
        compose.runOnIdle {
            val link = PlexLink.read(requireNotNull(saved))
            assertEquals("2", link.account.id)
            assertEquals("sam", link.account.access.token)
            assertEquals("sam-server", link.server.access.token)
            assertEquals(setOf("3"), link.sections)
            assertFalse(saved!!.username.contains("0432"))
            assertFalse(saved!!.username.contains("approval"))
        }
    }
}
