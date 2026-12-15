package app.tellyho.player

import android.app.Application
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class PlexDownloadTest {
    private val origin = "https://10-1-2-3.media.plex.direct:32400"
    private val link = PlexLink(PlexAccount("1", "Alice", PlexAccess("device", "alice")),
        PlexServer("machine", "Home", listOf(origin), PlexAccess("device", "stale-token")), setOf("8"))
    private val item = OfflineItem("a".repeat(64), "s", "42", "", "Film", "At sea", 0L, 90_000L,
        mediaId = "m", mediaType = "movie", plex = true)
    private val calls = mutableListOf<String>()
    private var account = """{"id":"1","subscription":{"active":true,"features":["pass"]}}"""
    private var owned = false
    private var ownerId = "2"
    private var home = false
    private var homeSubscription: Boolean? = true
    private var permission: Boolean? = true
    private var library: Boolean? = true
    private var providers = """{"machineIdentifier":"machine","myPlexSubscription":true,"allowSync":true}"""
    private var decision = """{"directPlayDecisionCode":1000}"""
    private var embedded = true
    private var responseError: Int? = null
    private var authorized = ""
    private var part = "{}"
    private var originalStatus = 200
    private var queueStatus = "available"
    private var convertingPolls = 0
    private var waitedMs = 0L
    private val files = mutableListOf<String>()
    private val video by lazy { javaClass.getResourceAsStream("/offline-sample.ts")!!.use { it.readBytes() } }

    private fun transfer(file: File, resume: OfflineResume = OfflineResume()) =
        OfflineTransfer(file, 4_000, vod = true, plex = download(item.copy(mediaType = "episode"))).download("", resume)

    @Test fun originalEpisodeDownloadsWithoutStartingTheQueueOrStreaming() {
        part = """{"key":"/library/parts/99/1730000000/file.mkv","accessible":true}"""
        val file = File.createTempFile("plex-original", ".part")
        try {
            val result = transfer(file)

            assertEquals(listOf("$origin/library/parts/99/1730000000/file.mkv?download=1"), files)
            assertEquals("8", authorized)
            assertArrayEquals(video, file.readBytes())
            assertEquals(video.size.toLong(), result.bytes)
            assertFalse(calls.any { it.contains("/downloadQueue") })
        } finally { file.delete() }
    }

    @Test fun refusedOriginalCannotUseTheQueueOrPromoteAPreviousPartialFile() {
        part = """{"key":"/library/parts/99/20/file.mp4"}"""
        originalStatus = 403
        val file = File.createTempFile("plex-denied", ".part")
        try {
            file.writeBytes(video)
            val failure = assertThrows(OfflineTransferException::class.java) {
                transfer(file, OfflineResume(video.size.toLong()))
            }

            assertTrue(failure.message.orEmpty().contains("permissions"))
            assertTrue(authorized.isEmpty())
            assertEquals(listOf("$origin/library/parts/99/20/file.mp4?download=1"), files)
            assertFalse(calls.any { it.contains("/downloadQueue") })
        } finally { file.delete() }
    }

    @Test fun conversionWaitsForServerApprovalAndStartsAFreshFile() {
        part = """{"key":"/library/parts/99/20/file.mp4"}"""
        originalStatus = 503
        convertingPolls = 6
        decision = """{"directPlayDecisionCode":3000,"generalDecisionCode":1001,"transcodeDecisionCode":1001}"""
        val file = File.createTempFile("plex-convert", ".part")
        try {
            file.writeBytes(ByteArray(5000))
            transfer(file, OfflineResume(17000, "\"partial\""))

            assertTrue(waitedMs > 7500)
            assertEquals(listOf("$origin/library/parts/99/20/file.mp4?download=1", "$origin/downloadQueue/4/item/6/media"), files)
            assertArrayEquals(video, file.readBytes())
            assertEquals("8", authorized)
            assertEquals("DELETE /downloadQueue/4/items/6", calls.last())
        } finally { file.delete() }
    }

    @Test fun aFailedOrDeniedConversionNeverOpensThePreparedFile() {
        decision = """{"directPlayDecisionCode":3000,"generalDecisionCode":1001,"transcodeDecisionCode":1001}"""
        queueStatus = "failed"
        assertTrue(failure().contains("transcoder"))
        queueStatus = "available"
        decision = """{"allowSync":false,"generalDecisionCode":1001,"transcodeDecisionCode":1001}"""
        assertTrue(failure().contains("declined"))
        assertTrue(authorized.isEmpty())
        assertTrue(files.isEmpty())
    }

    @Test fun stoppingWhilePlexPreparesAVideoReleasesTheQueueItem() {
        queueStatus = "transcoding"
        val task = download()
        try {
            assertThrows(OfflineTransferPaused::class.java) {
                task.prepare { if (waitedMs >= 500L) throw OfflineTransferPaused() }
            }
        } finally { task.finish() }
        assertEquals("DELETE /downloadQueue/4/items/6", calls.last())
        assertTrue(authorized.isEmpty())
    }

    @Test fun metadataCannotSendTheServerTokenToAnExternalFileOrOverrideAPartDenial() {
        part = """{"key":"https://elsewhere.example/part.mp4"}"""
        val task = download()
        assertEquals("$origin/downloadQueue/4/item/6/media", task.prepare {})
        task.finish()
        calls.clear()
        part = """{"key":"/library/parts/99/20/file.mp4","allowSync":0}"""
        assertTrue(failure().contains("accessible"))
        assertFalse(calls.any { it.contains("/downloadQueue") })
    }

    @Test fun authorizedMovieUsesOnlyItsServerApprovedDownloadAndRemovesTheQueueItem() {
        val download = download()
        val location = download.prepare {}
        assertEquals("$origin/downloadQueue/4/item/6/media", location)
        assertEquals("8", authorized)
        assertThrows(IllegalArgumentException::class.java) { download.request("https://elsewhere.example/movie") }
        download.finish()
        assertEquals("DELETE /downloadQueue/4/items/6", calls.last())
    }

    @Test fun verifiedOwnerCanDownloadAnEpisodeWhenOptionalFeatureAndSharingFlagsAreMissing() {
        account = """{"id":1,"subscription":{"active":true}}"""
        owned = true
        ownerId = ""
        library = null
        permission = null
        embedded = false
        val download = download(item.copy(mediaType = "episode", channelName = "S1 E2 · Scrubs"))
        assertEquals("$origin/downloadQueue/4/item/6/media", download.prepare {})
        assertTrue("GET /media/providers" in calls)
        assertTrue("GET /downloadQueue/4/item/6/decision" in calls)
        assertEquals("8", authorized)
        download.finish()
    }

    @Test fun subscriptionAndProfileFailuresAreDifferentFromServerAndLibraryDenials() {
        account = """{"id":1,"subscription":{"active":false,"features":["pass"]}}"""
        assertTrue(failure().contains("Plex Pass"))
        account = """{"id":2,"subscription":{"active":true,"features":["pass"]}}"""
        assertTrue(failure().contains("profile has changed"))
        account = """{"id":1,"roles":["plexpass"],"subscription":{"active":true}}"""
        library = false
        assertTrue(failure().contains("Allow Downloads"))
        library = null
        permission = null
        assertTrue(failure().contains("Allow Downloads"))
        assertFalse(calls.any { it.contains("/downloadQueue") })
    }

    @Test fun ownerStillCannotUseAnExplicitlyDeniedLibraryOrTitle() {
        owned = true
        ownerId = ""
        library = false
        assertTrue(failure().contains("library"))
        library = true
        permission = false
        assertTrue(failure().contains("this title"))
        assertFalse(calls.any { it.contains("/downloadQueue") })
    }

    @Test fun missingLibraryGrantForASharedUserNeedsBothServerAndTitlePermission() {
        library = null
        providers = """{"machineIdentifier":"machine","allowSync":false}"""
        assertTrue(failure().contains("Allow Downloads"))
        assertFalse(calls.any { it.contains("/downloadQueue") })
        providers = """{"machineIdentifier":"machine","allowSync":1}"""
        val download = download()
        assertEquals("$origin/downloadQueue/4/item/6/media", download.prepare {})
        download.finish()
    }

    @Test fun managedProfileCanUseItsHomeSubscriptionWithSharingAndWithoutOwnerId() {
        account = """{"id":1,"restricted":true,"subscription":{"active":false}}"""
        home = true
        ownerId = ""
        val download = download()
        assertEquals("$origin/downloadQueue/4/item/6/media", download.prepare {})
        assertTrue("GET https://clients.plex.tv/api/v2/home/users" in calls)
        download.finish()
    }

    @Test fun managedProfileCannotUseAnotherHomesServerOrARevokedSubscriptionOrShare() {
        account = """{"id":1,"restricted":true}"""
        ownerId = "3"
        assertTrue(failure().contains("Home server"))
        ownerId = "2"
        homeSubscription = false
        assertTrue(failure().contains("Plex Pass"))
        homeSubscription = true
        library = false
        assertTrue(failure().contains("Allow Downloads"))
        assertFalse(calls.any { it.contains("/downloadQueue") })
    }

    @Test fun transcodeDecisionNeverFallsBackToStreamingTheFile() {
        decision = """{"directPlayDecisionCode":3000}"""
        assertTrue(failure().contains("convert"))
        assertEquals("DELETE /downloadQueue/4/items/6", calls.last())
        assertFalse(calls.any { it.contains("/library/parts") })
        assertTrue(authorized.isEmpty())
    }

    @Test fun queueFailuresDistinguishExpiredSignInFromDenialAndUnsupportedServer() {
        responseError = 401
        assertTrue(failure().contains("sign-in expired"))
        responseError = 403
        assertTrue(failure().contains("refused the download"))
        responseError = 404
        assertTrue(failure().contains("Update Plex Media Server"))
        assertTrue(authorized.isEmpty())
    }

    private fun failure(): String {
        val task = download()
        try {
            return assertThrows(OfflineTransferException::class.java) { task.prepare {} }.message.orEmpty()
        } finally { task.finish() }
    }

    private fun download(media: OfflineItem = item): PlexDownload {
        val transport = PlexTransport { url, access, method, _ ->
            val path = url.removePrefix(origin).substringBefore('?')
            calls += "$method $path"
            if (path.startsWith("https://")) {
                assertEquals("alice", access.token)
                val data = when (path) {
                    "https://plex.tv/api/v2/user" -> account
                    "https://clients.plex.tv/api/v2/resources" -> """[{"clientIdentifier":"machine","provides":"server","owned":$owned,
                        "home":$home,"ownerId":"$ownerId","accessToken":"fresh-server-token","connections":[{"uri":"$origin"}]}]"""
                    "https://clients.plex.tv/api/v2/home/users" -> """{"subscription":$homeSubscription,"users":[
                        {"id":1,"title":"Alice","uuid":"alice-id","restricted":true},
                        {"id":2,"title":"Admin","uuid":"admin-id","admin":true}]}"""
                    else -> error("Unexpected account endpoint $path")
                }
                data.toByteArray()
            } else {
                // Server discovery does not send credentials. All subsequent requests use the selected profile's current grant.
                assertEquals(if (path == "/identity") "" else "fresh-server-token", access.token)
                val kind = if (media.mediaType == "episode") "show" else "movie"
                val body = when ("$method $path") {
                    "GET /identity" -> """{"machineIdentifier":"machine"}"""
                    "GET /media/providers" -> providers
                    "GET /library/metadata/42" -> """{"allowSync":false,"librarySectionID":8,"Metadata":[{"title":"At sea","ratingKey":"42",
                        "type":"${media.mediaType}","allowSync":$permission,"Media":[{"Part":[$part]}]}]}"""
                    "GET /library/sections" -> """{"allowSync":false,"Directory":[{"key":"8","type":"$kind","title":"Family","allowSync":$library}]}"""
                    "POST /downloadQueue" -> {
                        responseError?.let { throw PlexFailure("no access", it) }
                        """{"DownloadQueue":[{"id":4}]}"""
                    }
                    "POST /downloadQueue/4/add" -> {
                        val options = URL(url).query.split("&")
                        assertTrue("subtitles=embedded" in options)
                        assertFalse("hasMDE=1" in options)
                        assertTrue((if (files.isEmpty()) "directPlay=1" else "directPlay=0") in options)
                        """{"AddedQueueItems":[{"id":6,"key":"/library/metadata/42"}]}"""
                    }
                    "GET /downloadQueue/4/items/6" -> {
                        val status = if (convertingPolls-- > 0) "transcoding" else queueStatus
                        """{"DownloadQueueItem":[{"id":6,"queueId":4,"key":"/library/metadata/42","status":"$status","DecisionResult":${if (embedded) decision else "null"}}]}"""
                    }
                    "GET /downloadQueue/4/item/6/decision" -> decision
                    "DELETE /downloadQueue/4/items/6" -> "{}"
                    else -> error("Unexpected Plex request $method $path")
                }
                """{"MediaContainer":$body}""".toByteArray()
            }
        }
        return PlexDownload(media, { link }, transport, waitForServer = { waitedMs += it }, openFile = { address, access ->
            assertEquals("fresh-server-token", access.token)
            files += address
            val original = address.endsWith("?download=1")
            object : HttpURLConnection(URL(address)) {
                override fun getResponseCode() = if (original) originalStatus else 200
                override fun getContentType() = "video/mp2t"
                override fun getContentLengthLong() = video.size.toLong()
                override fun getHeaderField(name: String?) = null
                override fun getInputStream() = video.inputStream().also {
                    if (!original) assertNull(getRequestProperty("Range"))
                }
                override fun connect() = Unit
                override fun disconnect() = Unit
                override fun usingProxy() = false
            }
        }) { authorized = it }
    }
}
