package app.tellyho.player

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowStatFs
import java.io.IOException

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class PlexIntegrationTest {
    private lateinit var context: Context
    private lateinit var store: LibraryStore
    private lateinit var repository: LibraryRepository
    private val origin = "https://10-1-2-3.media.plex.direct:32400"
    private fun link(user: String = "alice", server: String = "server") = PlexLink(
        PlexAccount(user, "Personal", PlexAccess("device", "fake-account-token")),
        PlexServer(server, "Shared", listOf(origin), PlexAccess("device", "fake-server-token")), setOf("8", "12"))

    @Before fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        context.deleteDatabase("plex-test.db")
        store = LibraryStore(context, TestSecrets(), "plex-test.db")
        repository = LibraryRepository(context, TestSecrets(), store)
        repository.preferences.edit().clear().commit()
    }
    @After fun tearDown() {
        store.close()
        context.deleteDatabase("plex-test.db")
        repository.preferences.edit().clear().commit()
    }

    @Test fun signInUsesThePlexApprovalPageAndNeverPutsTokensInItsAddress() {
        val pin = PlexPin("123", "code-123", 300)

        val uri = pin.browserUri("device")

        assertEquals("https", uri.scheme)
        assertEquals("app.plex.tv", uri.host)
        assertTrue(uri.fragment.orEmpty().contains("code=code-123"))
        assertFalse(uri.toString().contains("token", true))
    }

    @Test fun aSharedAccountImportsJustItsChosenLibrariesAndSyncsOnlyWhenEnabled() = runBlocking {
        ShadowStatFs.registerStats(context.cacheDir, 300_000, 280_000, 280_000)
        val progress = mutableListOf<String>()
        var polls = 0
        var incomplete = false
        var revoked = false
        val transport = PlexTransport { url, access, method, probe ->
            assertEquals("device", access.client)
            assertFalse(url.contains("token", ignoreCase = true))
            val path = java.net.URI(url).path
            val data = when (path) {
                "/api/v2/pins" -> {
                    assertEquals("POST", method)
                    assertTrue(url.endsWith("strong=true"))
                    """{"id":201,"code":"a1b2c3","expiresIn":900}"""
                }
                "/api/v2/pins/201" -> {
                    assertTrue(access.token.isEmpty())
                    if (polls++ == 0) """{"authToken":null}""" else """{"authToken":"account-token"}"""
                }
                "/api/v2/user" -> {
                    assertEquals("account-token", access.token)
                    """{"id":42,"title":"Viewer"}"""
                }
                "/api/v2/resources" -> {
                    assertEquals("account-token", access.token)
                    if (revoked) throw PlexFailure("Expired", 401)
                    """[{"provides":"server","clientIdentifier":"machine","name":"Shared","accessToken":"server-token",
                        "connections":[{"uri":"https://old.server.plex.direct","local":true},{"uri":"$origin"}]}]"""
                }
                "/identity" -> {
                    assertTrue(access.token.isEmpty())
                    assertTrue(probe)
                    if (url.startsWith(origin)) """{"MediaContainer":{"machineIdentifier":"machine"}}"""
                    else """{"MediaContainer":{"machineIdentifier":"different"}}"""
                }
                else -> {
                    assertTrue(url.startsWith(origin + "/"))
                    assertEquals("server-token", access.token)
                    val body = when (path) {
                        "/library/sections" -> """{"Directory":[{"type":"movie","key":"8","title":"Films"},
                            {"type":"show","key":"12","title":"TV"},{"type":"movie","key":"20","title":"Not selected"}]}"""
                        "/library/sections/8/all" -> if (incomplete) """{"size":0,"totalSize":3}""" else
                            """{"Metadata":[{"type":"movie","title":"A film","ratingKey":"100","duration":600000,"viewOffset":35000,"lastViewedAt":3500}]}"""
                        "/library/sections/12/all" -> if ("type=4" in url) """{"Metadata":[{"grandparentRatingKey":"123","viewOffset":180000}]}"""
                            else """{"Metadata":[{"type":"show","ratingKey":"123","title":"Series"}]}"""
                        "/library/metadata/123/allLeaves" -> """{"Metadata":[{"type":"episode","title":"Pilot","ratingKey":"124",
                            "grandparentRatingKey":"123","parentIndex":1,"index":1,"duration":1800000,"viewOffset":180000,"lastViewedAt":4500}]}"""
                        "/library/metadata/100" -> """{"Metadata":[{"ratingKey":"100","Media":[{"Part":[{"key":"/library/parts/105/1252/file.mp4"}]}]}]}"""
                        "/:/progress", "/:/scrobble" -> { progress.add(url.removePrefix(origin)); "{}" }
                        else -> throw AssertionError("Unexpected route: $path")
                    }
                    """{"MediaContainer":$body}"""
                }
            }
            data.encodeToByteArray()
        }
        val cloud = PlexCloud("device", transport)
        val pin = cloud.pin(manual = false)
        assertNull(cloud.poll(pin))
        val user = requireNotNull(cloud.poll(pin))
        val server = cloud.servers(user).single()
        val sections = PlexSession.connect(server, transport).libraries()
        assertEquals(listOf("Films", "TV", "Not selected"), sections.map { it.name })
        val connection = PlexLink(user, server, setOf("8", "12")).connection()
        store.saveSource("p", "Home", "plex", connection)
        val client = LibraryRepository(context, TestSecrets(), store, transport)

        assertTrue(client.refresh("p"))

        val film = store.library("movie").single()
        assertEquals("plex-media://p/library/parts/105/1252/file.mp4", client.playbackUrl(film).first)
        assertTrue(store.unfinished().isEmpty())
        assertTrue(store.episodes(store.library("series").single().id).isEmpty())
        client.plex.report(film, 5000, 600000, complete = false)
        assertTrue(progress.isEmpty())
        client.preferences.edit().putBoolean("syncPlex", true).commit()
        assertTrue(client.refresh("p"))
        assertEquals(listOf(180000L, 35000L), store.unfinished().map { it.position })
        client.plex.report(film, 8000, 600000, complete = false)
        client.plex.report(film, 600000, 600000, complete = true)
        assertEquals(listOf("/:/progress?key=100&identifier=com.plexapp.plugins.library&time=8000&state=stopped",
            "/:/scrobble?key=100&identifier=com.plexapp.plugins.library"), progress)
        incomplete = true
        assertFalse(client.refresh("p"))
        assertEquals(film.id, store.library("movie").single().id)
        revoked = true
        assertFalse(client.refresh("p"))
        assertNull(store.source("p"))
        assertTrue(store.library("movie").isEmpty())
        assertFalse(client.preferences.getBoolean("syncPlex", false))
    }

    @Test fun plexFindsCompletedEpisodesAndNewReleasesWithoutImportingHistoryWhenSyncIsOff() = runBlocking {
        ShadowStatFs.registerStats(context.cacheDir, 300_000, 280_000, 280_000)
        store.saveSource("p", "Home", "plex", link().connection())
        var count = 2
        var episodeRequests = 0
        val transport = PlexTransport { url, _, _, _ ->
            val path = java.net.URI(url).path
            val body = when (path) {
                "/api/v2/resources" -> throw IOException("Use the cached local server")
                "/identity" -> """{"machineIdentifier":"server"}"""
                "/library/sections" -> """{"Directory":[{"type":"show","key":"12","title":"TV"}]}"""
                "/library/sections/12/all" -> if ("type=4" in url) """{"Metadata":[]}""" else
                    """{"Metadata":[{"type":"show","ratingKey":"10","title":"Waves","leafCount":$count,"viewedLeafCount":1,"lastViewedAt":2000}]}"""
                "/library/metadata/10/allLeaves" -> {
                    episodeRequests++
                    val entries = (1..count).joinToString(",") { i ->
                        """{"type":"episode","ratingKey":"1$i","title":"Part $i","parentIndex":1,"index":$i,
                            "duration":120000,"lastViewedAt":2000,"viewCount":${if (i == 2) 0 else 1}}"""
                    }
                    """{"Metadata":[$entries]}"""
                }
                else -> throw AssertionError("Unexpected path $path")
            }
            """{"MediaContainer":$body}""".encodeToByteArray()
        }
        val client = LibraryRepository(context, TestSecrets(), store, transport)
        assertTrue(client.refresh("p"))
        assertEquals(0, episodeRequests)
        client.preferences.edit().putBoolean("syncPlex", true).commit()
        assertTrue(client.refresh("p"))
        val second = store.unfinished().single()
        assertEquals("Part 2", second.name)

        client.preferences.edit().putBoolean("syncPlex", false).commit()
        store.progress(second, second.duration, second.duration)
        assertTrue(client.refresh("p"))
        assertEquals(1, episodeRequests)
        count = 3
        assertTrue(client.refresh("p"))
        assertEquals(2, episodeRequests)
        val third = store.unfinished().single()
        assertEquals("Part 3", third.name)
        assertEquals(0L, third.position)
    }

    @Test fun discoveryKeepsOnlySecureServersAndOrdersLocalBeforeRemoteAndRelay() {
        val resources = JSONArray("""[
            {"name":"Library","clientIdentifier":"machine","provides":"server","accessToken":"test","connections":[
              {"uri":"https://relay.plex.direct:9999","relay":true},{"uri":"https://external.plex.direct:32400"},
              {"uri":"$origin/","local":true},{"uri":"http://insecure.plex.direct/"},
              {"uri":"https://server.plex.direct.provider.example:443"},{"uri":"https://bad@server.plex.direct:32400"},
              {"uri":"https://server.plex.direct:32400/malicious"},{"uri":"https://server.plex.direct:32400?token=other"}
            ]},
            {"clientIdentifier":"player","provides":"player","accessToken":"mock","connections":[{"uri":"$origin"}]},
            {"clientIdentifier":"no-access","provides":"server","connections":[{"uri":"$origin"}]}
        ]""")

        val server = plexServers(resources, "local-client").single()

        assertEquals("test", server.access.token)
        assertEquals("local-client", server.access.client)
        assertEquals(listOf(origin, "https://external.plex.direct:32400", "https://relay.plex.direct:9999"), server.endpoints)
    }

    @Test fun anAccountChangeRequiresSignOutWhichAlsoRemovesLocalProgressAndDisablesSync() {
        store.saveSource("tv", "Channels", "xtream", Connection("https://provider.example", "user", "test"))
        store.saveSource("p", "Home", "plex", link().connection())
        val item = Channel(sourceId = "p", key = "1", type = "movie", name = "Title")
        store.stage(listOf(item))
        store.commitCatalogue("p")
        repository.preferences.edit().putBoolean("syncPlex", true).commit()
        store.progress(item, 120_000, 600_000)
        val saved = PlexLink.read(store.connection("p"))
        assertEquals(setOf("8", "12"), saved.sections)
        assertEquals("fake-account-token", saved.account.access.token)
        assertEquals("fake-server-token", saved.server.access.token)
        assertThrows(IllegalArgumentException::class.java) { store.saveSource("p", "Home", "plex", link(user = "other").connection()) }
        assertThrows(IllegalArgumentException::class.java) { store.saveSource("p", "Home", "plex", link(server = "other").connection()) }
        assertThrows(IllegalArgumentException::class.java) { store.saveSource("p", "Home", "m3u", Connection("https://example.test")) }

        repository.forgetPlex("p")

        assertNull(store.item(item.id))
        assertTrue(store.unfinished().isEmpty())
        assertEquals(listOf("tv"), store.sources().map { it.id })
        assertFalse(repository.preferences.getBoolean("syncPlex", false))
    }

    @Test fun aLostShareHidesPrivateTitlesAndBlocksStalePlaybackUntilTheLibraryIsRestored() {
        store.saveSource("p", "Home", "plex", link().connection())
        val item = Channel(sourceId = "p", key = "123", type = "movie", name = "Family film")
        store.stage(listOf(item))
        store.commitCatalogue("p")
        store.progress(item, 105_000L, 450_000L)

        repository.plex.restrict("p")

        assertTrue(store.library("movie").isEmpty())
        assertTrue(store.unfinished().isEmpty())
        assertThrows(PlexFailure::class.java) { repository.playbackUrl(item) }
        store.stage(listOf(item))
        store.commitCatalogue("p")
        assertEquals(105_000L, store.unfinished().single().position)
    }

    @Test fun plexMetadataAndXtreamIdsProduceOneMovieWithSecureArtworkAndAccurateResumeTime() {
        store.saveSource("tv", "TV", "xtream", Connection("https://provider.example", "user", "test"))
        store.saveSource("p", "Plex", "plex", link().connection())
        val title = plexItem(JSONObject("""{
            "ratingKey":"123","type":"movie","title":"A story","year":2017,
            "duration":600000,"viewOffset":95000,"lastViewedAt":1000,"thumb":"/library/metadata/123/thumb/456",
            "Genre":[{"tag":"Adventure"}],"Guid":[{"id":"imdb://tt1234567"},{"id":"tmdb://31"}],
            "Media":[{"videoResolution":"4k","container":"mkv"}]
        }"""), "p", "Films")
        val other = Channel(sourceId = "tv", key = "444", type = "movie", name = "A story HD")
            .withProviderIds(JSONObject("""{"tmdb_id":31,"imdb_id":null,"release_date":"2017-03-19"}"""))
        store.stage(listOf(title, other))
        store.commitCatalogue("tv")
        store.commitCatalogue("p")
        assertTrue(store.unfinished().isEmpty())

        val result = store.library("movie").single()

        assertEquals("p", result.sourceId)
        assertEquals(2, result.versions.size)
        assertEquals("4K", result.quality)
        assertEquals("Adventure", result.genres)
        assertEquals("tt1234567", result.imdb)
        assertEquals("plex-art://p/library/metadata/123/thumb/456", result.logo)
        store.importPlexProgress(listOf(title))
        assertEquals(95_000L, store.unfinished().single().position)
        store.progress(title, 150_000L, 600_000L)
        store.importPlexProgress(listOf(title))
        assertEquals(150_000L, store.unfinished().single().position)
    }

    @Test fun episodeMetadataStaysWithItsParentAndRemoteArtLinksAreIgnored() {
        val parent = Channel(id = "series", sourceId = "p", type = "series", key = "30", name = "Series")
        val row = JSONObject("""{"type":"episode","grandparentRatingKey":"30","ratingKey":"41","title":"Part one",
            "index":1,"parentIndex":2,"thumb":"https://other.test/fake","duration":34000,"viewCount":1}""")

        val episode = plexItem(row, "p", "Series", parent)

        assertEquals("series", episode.parentId)
        assertEquals(2, episode.season)
        assertEquals(1, episode.episode)
        assertEquals(34_000L, episode.position)
        assertEquals("", episode.logo)
        assertThrows(PlexFailure::class.java) { plexItem(row.put("grandparentRatingKey", "99"), "p", "Series", parent) }
    }

    @Test fun pageTraversalCompletesSmallPagesAndRejectsPartialAndRepeatedRows() {
        val keys = mutableListOf<String>()
        val paths = mutableListOf<String>()

        plexPages("/library/sections/3/all", { path ->
            paths.add(path)
            JSONObject("""{"size":1,"totalSize":2,"Metadata":[{"ratingKey":"${paths.size}"}]}""")
        }) { keys.add(it.getString("ratingKey")) }

        assertEquals(listOf("1", "2"), keys)
        assertTrue(paths.last().contains("X-Plex-Container-Start=1"))
        assertThrows(PlexFailure::class.java) { plexPages("/library", { JSONObject("""{"size":0,"totalSize":4}""") }) {} }
        assertThrows(PlexFailure::class.java) { plexPages("/library", { JSONObject("""{"totalSize":2,"Metadata":[{"ratingKey":"1"}]}""") }) {} }
    }

    @Test fun mediaPathsOnlyAcceptTheRequestedItemSingleLocalPart() {
        fun metadata(path: String) = JSONObject("""{"Metadata":[{"ratingKey":"31","Media":[{"Part":[{"key":"$path"}]}]}]}""")
        val file = "/library/parts/1/1000/file.mkv"

        assertEquals(file, plexPart(metadata(file), "31"))
        assertThrows(PlexFailure::class.java) { plexPart(metadata(file), "88") }
        for (invalid in listOf("https://invalid.test/file.mp4", file + "?token=unsafe", "/library/parts/99/../file.mkv")) {
            assertThrows(PlexFailure::class.java) { plexPart(metadata(invalid), "31") }
        }
        val twoParts = JSONObject("""{"Metadata":[{"ratingKey":"31","Media":[{"Part":[{"key":"$file"},{"key":"$file"}]}]}]}""")
        assertThrows(PlexFailure::class.java) { plexPart(twoParts, "31") }
    }

    @Test fun seekRequiresRequestedByteRangeAndRejectsAnUnexpectedBeginning() {
        assertNull(plexByteRange(0, -1))
        assertEquals("bytes=1024-", plexByteRange(1024, -1))
        assertEquals("bytes=1024-2047", plexByteRange(1024, 1024))
        assertEquals(1024, plexResponseLength(1024, -1, 206, "bytes 1024-2047/2048", 1024))
        assertThrows(IOException::class.java) { plexResponseLength(1024, -1, 206, "bytes 0-1023/2048", 1024) }
        assertThrows(IOException::class.java) { plexResponseLength(1024, -1, 200, null, 2048) }
    }

}
