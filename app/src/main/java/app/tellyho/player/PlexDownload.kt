package app.tellyho.player

import android.os.SystemClock
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection

private const val accountRequired = "Plex couldn’t confirm Downloads for this profile. Check its Plex Pass or choose an eligible Plex Home profile."
private const val sharedPermission = "This profile can’t download from this library. Ask the server owner to enable Allow Downloads in Plex."
private const val titleChanged = "This Plex title or library has changed. Refresh Plex and select the title again."
private const val queueUnavailable = "The server didn’t provide a Plex download queue. Update Plex Media Server and retry."
private const val conversionFailed = "Plex couldn’t convert this video for download. Check the server’s transcoder and free space, or try another version."
private const val denied = "Plex declined this download for the selected profile."

// A MediaContainer can disallow syncing a whole collection while a contained title allows it.
// Only a flag on the selected library or title describes that individual resource.
internal fun plexDownloadPermission(row: JSONObject): Boolean? =
    if (row.isNull("allowSync")) null else row.plexFlag("allowSync") == true

private fun JSONObject.includesPass(name: String): Boolean {
    val flags = optJSONArray(name) ?: return false
    return (0 until flags.length()).any { index ->
        val value = flags.optJSONObject(index)?.text("id") ?: flags.optString(index)
        value.lowercase() in setOf("pass", "plexpass", "plex_pass", "downloads", "sync")
    }
}

private fun JSONObject.personalPass(): Boolean {
    val subscription = optJSONObject("subscription")
    val active = subscription?.plexFlag("active") ?: plexFlag("subscriptionActive")
    if (active == false) return false
    if (includesPass("roles")) return true
    if (active != true || subscription == null) return false
    // Some responses have a plan and no features. A Remote Watch Pass is not a Plex Pass.
    val plan = subscription.text("plan").lowercase()
    if ("remote" in plan) return false
    return subscription.includesPass("features") || plan in setOf("lifetime", "plexpass", "plex_pass")
}

private enum class DownloadStep { Profile, Server, Library, Queue }

// Obtain a fresh server token for the selected profile. Never fall back to another profile’s
// session or to the streaming URL if Plex rejects or cannot prepare an offline download.
internal class PlexDownload(
    private val item: OfflineItem,
    private val link: () -> PlexLink,
    private val fetch: PlexTransport,
    private val waitForServer: (Long) -> Unit = Thread::sleep,
    private val openFile: (String, PlexAccess) -> HttpURLConnection = { address, access -> plexRequest(address, access) },
    private val authorizeSection: (String) -> Unit = {},
) {
    private var current: PlexSession? = null
    private var location = ""
    private var cleanup = ""
    private var step = DownloadStep.Profile
    private var originalSection = ""

    fun prepare(convert: Boolean = false, checkActive: () -> Unit): String {
        step = DownloadStep.Profile
        checkActive()
        try {
            val saved = link()
            if (!item.plex || !item.isVod || !plexNumber.matches(item.channelKey)) throw OfflineTransferException(titleChanged)
            val account = saved.account
            val profile = JSONObject(fetch("https://plex.tv/api/v2/user?includeSubscriptions=1", account.access).decodeToString())
            if (profile.text("id") != account.id) {
                throw OfflineTransferException("The signed-in Plex profile has changed. Reconnect the profile that saved this title.")
            }
            checkActive()
            val cloud = PlexCloud(account.access.client, fetch)
            val server = cloud.servers(account).singleOrNull { it.id == saved.server.id }
                ?: throw OfflineTransferException("This server is no longer listed for this Plex profile. Refresh Plex or check sharing.")
            step = DownloadStep.Server
            checkActive()
            val session = PlexSession.connect(server, fetch)
            current = session
            val capabilities by lazy {
                checkActive()
                val data = session.container("/media/providers")
                if (data.text("machineIdentifier") != server.id) throw OfflineTransferException("Plex couldn’t verify this server. Refresh Plex and try again.")
                data
            }
            val managed = profile.plexFlag("restricted") == true
            val owner = !managed && server.owned && (server.ownerId.isBlank() || server.ownerId == account.id)
            if (managed) {
                step = DownloadStep.Profile
                checkActive()
                val members = cloud.profiles(account)
                val selected = members.singleOrNull { it.id == account.id && it.managed && !it.admin }
                val admin = members.singleOrNull { it.admin && !it.managed }
                if (selected == null || admin == null || server.owned ||
                    (if (server.ownerId.isBlank()) !server.home else server.ownerId != admin.id)) {
                    throw OfflineTransferException("Plex couldn’t verify this managed profile’s Home server. Check the selected profile and server.")
                }
                step = DownloadStep.Server
                val adminPass = selected.homeSubscription ?: (server.ownerId == admin.id && capabilities.plexFlag("myPlexSubscription") == true)
                if (!adminPass) throw OfflineTransferException("Plex couldn’t verify an active Plex Pass for this Home’s admin.")
            } else if (!profile.personalPass()) {
                // The owner's server can attest to its own subscription when the user response
                // omits features. Never use that subscription for an independent shared account.
                if (!owner || profile.optJSONObject("subscription")?.plexFlag("active") == false ||
                    profile.plexFlag("subscriptionActive") == false || capabilities.plexFlag("myPlexSubscription") != true) {
                    throw OfflineTransferException(accountRequired)
                }
            }

            step = DownloadStep.Library
            val key = "/library/metadata/" + item.channelKey
            checkActive()
            val metadata = session.container(key)
            val row = metadata.optJSONArray("Metadata")?.optJSONObject(0) ?: throw OfflineTransferException(titleChanged)
            val section = row.text("librarySectionID").ifEmpty { metadata.text("librarySectionID") }
            if (row.text("ratingKey") != item.channelKey || row.text("type") != item.mediaType ||
                section !in saved.sections || row.text("title").take(255) != item.title) {
                throw OfflineTransferException(titleChanged)
            }
            val titleAllowed = plexDownloadPermission(row)
            if (titleAllowed == false) throw OfflineTransferException("Plex disabled downloads for this title. Try another version.")
            checkActive()
            val expectedType = if (item.mediaType == "episode") "show" else "movie"
            val directory = session.libraries().singleOrNull { it.id == section && it.type == expectedType }
                ?: throw OfflineTransferException(titleChanged)
            if (directory.downloadsAllowed == false) throw OfflineTransferException(if (owner)
                "Your Plex server disabled downloads for this library. Check the library settings and refresh Plex." else sharedPermission)
            if (!owner && directory.downloadsAllowed == null && (titleAllowed != true || plexDownloadPermission(capabilities) != true)) {
                throw OfflineTransferException(sharedPermission)
            }
            val versions = row.optJSONArray("Media") ?: throw OfflineTransferException(titleChanged)
            val index = (0 until versions.length()).firstOrNull { index ->
                val media = versions.optJSONObject(index) ?: return@firstOrNull false
                val parts = media.optJSONArray("Part") ?: return@firstOrNull false
                val part = parts.optJSONObject(0) ?: return@firstOrNull false
                parts.length() == 1 && part.plexFlag("exists") != false && part.plexFlag("accessible") != false &&
                    plexDownloadPermission(media) != false && plexDownloadPermission(part) != false
            } ?: throw OfflineTransferException("Plex has no accessible single file for this download. Check the source file on the server.")
            val part = versions.getJSONObject(index).getJSONArray("Part").getJSONObject(0).text("key")
            // Plex applies its download permission to this request. Never use an unmarked playback URL.
            if (!convert && plexPartPath.matches(part) && part.substringAfterLast('.').lowercase() in supportedFiles) {
                checkActive()
                originalSection = section
                location = session.base + part + "?download=1"
                return location
            }
            step = DownloadStep.Queue
            return prepareQueue(session, key, section, index, convert, checkActive)
        } catch (error: OfflineTransferPaused) { throw error }
        catch (error: OfflineTransferException) { throw error }
        catch (error: PlexFailure) {
            throw OfflineTransferException(when {
                error.status in listOf(401, 498) -> "Plex sign-in expired. Reconnect this profile and retry."
                error.status == 403 -> when (step) {
                    DownloadStep.Profile -> "Plex denied access to this profile. Sign in and choose the profile again."
                    DownloadStep.Server, DownloadStep.Library -> "Plex denied access to this server or title. Refresh the library and check sharing."
                    DownloadStep.Queue -> "Plex refused the download request. Check Downloads access for this profile on the server."
                }
                step == DownloadStep.Queue && error.status in listOf(400, 404, 405, 501) -> queueUnavailable
                else -> error.userMessage
            })
        } catch (_: IOException) {
            throw OfflineTransferException(if (step == DownloadStep.Profile) "Couldn’t reach plex.tv to verify this profile. Check your internet connection and retry." else PlexOffline)
        } catch (_: Exception) {
            throw OfflineTransferException(when (step) {
                DownloadStep.Profile -> "Plex didn’t return a valid profile. Sign in again and retry."
                DownloadStep.Server -> "Couldn’t verify the Plex server. Refresh Plex and try again."
                DownloadStep.Library -> titleChanged
                DownloadStep.Queue -> queueUnavailable
            })
        }
    }

    private fun prepareQueue(session: PlexSession, key: String, section: String, index: Int, convert: Boolean, checkActive: () -> Unit): String {
        fun container(path: String, method: String = "GET"): JSONObject {
            checkActive()
            return JSONObject(fetch(session.base + path, session.server.access, method).decodeToString()).getJSONObject("MediaContainer")
        }
        val queue = container("/downloadQueue", "POST").getJSONArray("DownloadQueue").getJSONObject(0).text("id")
        if (!plexNumber.matches(queue)) throw OfflineTransferException(queueUnavailable)
        val path = "/downloadQueue/" + queue
        // The Android decision profile can reject implicit subtitles=auto when a track is selected.
        // Keep subtitles in the single offline file and let Plex evaluate the device profile.
        val format = if (convert) "&directPlay=0&directStream=0&directStreamAudio=0" else "&directPlay=1"
        val result = container(path + "/add?keys=" + encoded(key) + format +
            "&protocol=http&subtitles=embedded&mediaIndex=$index&partIndex=0", "POST")
        val added = result.getJSONArray("AddedQueueItems").getJSONObject(0)
        val id = added.text("id")
        if (added.text("key") != key || !plexNumber.matches(id)) throw OfflineTransferException(queueUnavailable)
        cleanup = path + "/items/" + id
        val resource = path + "/item/" + id
        val deadline = SystemClock.elapsedRealtime() + 30 * 60_000L
        var delayMs = 500L
        while (SystemClock.elapsedRealtime() < deadline) {
            val status = container(cleanup).getJSONArray("DownloadQueueItem").getJSONObject(0)
            if (status.text("key") != key || status.text("id") != id || status.text("queueId") != queue) {
                throw OfflineTransferException(queueUnavailable)
            }
            val state = status.text("status").lowercase()
            val embedded = status.optJSONObject("DecisionResult")
            if (plexDownloadPermission(status) == false || (embedded != null && plexDownloadPermission(embedded) == false)) {
                throw OfflineTransferException(denied)
            }
            when (state) {
                "available" -> {
                    val decision = embedded?.takeIf { it.has("directPlayDecisionCode") || it.has("generalDecisionCode") }
                        ?: container(resource + "/decision")
                    if (plexDownloadPermission(decision) == false) throw OfflineTransferException(denied)
                    val direct = decision.optInt("directPlayDecisionCode", -1) == 1000 && decision.optInt("generalDecisionCode", 1000) == 1000
                    val converted = decision.optInt("generalDecisionCode", -1) == 1001 &&
                        decision.optInt("transcodeDecisionCode", 1001) == 1001
                    if (!direct && !converted) throw OfflineTransferException(conversionFailed)
                    checkActive()
                    authorizeSection(section)
                    location = session.base + resource + "/media"
                    return location
                }
                "failed", "error" -> throw OfflineTransferException(conversionFailed)
                "cancelled", "canceled" -> throw OfflineTransferException("Plex cancelled the download. Retry when the server is ready.")
                "waiting", "queued", "pending", "processing", "transcoding", "downloading", "initializing", "new" -> Unit
                else -> throw OfflineTransferException("Plex returned an unfamiliar download status. Update Plex Media Server and retry.")
            }
            var remaining = delayMs
            while (remaining > 0) {
                checkActive()
                waitForServer(500L)
                remaining -= 500
            }
            delayMs = (delayMs * 2).coerceAtMost(10_000L)
        }
        throw OfflineTransferException("Plex took over 30 minutes to prepare this video. Check the server’s conversion queue and retry.")
    }

    fun needsConversion(status: Int) = originalSection.isNotEmpty() && (status == 503 || status == 509)

    fun confirmOriginal() {
        if (originalSection.isNotEmpty()) authorizeSection(originalSection)
    }

    fun request(address: String): HttpURLConnection {
        val session = checkNotNull(current)
        require(location.isNotBlank() && address == location)
        return openFile(location, session.server.access).apply { setRequestProperty("Accept", "*/*") }
    }

    fun finish() {
        val session = current ?: return
        if (cleanup.isNotBlank()) runCatching { fetch(session.base + cleanup, session.server.access, "DELETE", probe = true) }
        cleanup = ""
        location = ""
        originalSection = ""
        current = null
    }
}
