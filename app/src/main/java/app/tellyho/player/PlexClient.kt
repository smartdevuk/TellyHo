package app.tellyho.player

import android.net.Uri
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.util.zip.GZIPInputStream

internal class PlexFailure(
    val userMessage: String,
    val status: Int = 0,
    val revoked: Boolean = false,
) : IOException(userMessage)

internal const val PlexOffline = "Couldn’t reach Plex. Check the server’s secure connection and remote access, or try again later."
internal const val PlexInvalid = "Plex returned incomplete library data. Refresh again later."
internal const val PlexSignInAgain = "Plex access has ended. Sign in again to reconnect."
internal val plexNumber = Regex("[1-9][0-9]{0,18}")
private val serverKey = Regex("[a-zA-Z0-9_-]{1,100}")
private val serverHost = Regex("(?:[a-zA-Z0-9-]+\\.)+plex\\.direct", RegexOption.IGNORE_CASE)
internal val plexArtPath = Regex("/library/metadata/[1-9][0-9]*/thumb(?:/[0-9]+)?")
internal val plexPartPath = Regex("/library/parts/[1-9][0-9]*(?:/[0-9]+)?/file\\.[a-zA-Z0-9]{1,12}")
private fun String.isHeaderValue() = length in 1..8192 && all { it in '!'..'~' }
internal fun JSONObject.text(name: String) = if (isNull(name)) "" else optString(name).trim()

// Only Plex-issued TLS endpoints from the signed-in account are eligible to receive a server token.
internal fun securePlexOrigin(value: String): Boolean {
    val uri = runCatching { URI(value) }.getOrNull() ?: return false
    return uri.scheme == "https" && serverHost.matches(uri.host.orEmpty()) &&
        (uri.port == -1 || uri.port in 1..65535) && uri.rawUserInfo == null && uri.rawQuery == null &&
        uri.rawFragment == null && uri.rawPath.isNullOrEmpty()
}
internal class PlexAccess(val client: String, val token: String)
internal class PlexServer(val id: String, val name: String, val endpoints: List<String>, val access: PlexAccess,
                          val owned: Boolean = false, val ownerId: String = "", val home: Boolean = false)
internal class PlexAccount(val id: String, val name: String, val access: PlexAccess, val home: Boolean? = null, val pinProtected: Boolean = false)
internal class PlexProfile(val id: String, val uuid: String, val name: String, val locked: Boolean, val managed: Boolean,
                           val admin: Boolean, val homeSubscription: Boolean? = null)

internal fun JSONObject.plexFlag(key: String): Boolean? = when (text(key).lowercase()) {
    "true", "1" -> true
    "false", "0" -> false
    else -> null
}

internal class PlexLibrary(val id: String, val name: String, val type: String, val downloadsAllowed: Boolean? = null)
internal class PlexPin(val id: String, val code: String, val lifetime: Int) {
    fun browserUri(client: String): Uri = Uri.parse("https://app.plex.tv/auth#?clientID=" + encoded(client) +
        "&code=" + encoded(code) + "&context%5Bdevice%5D%5Bproduct%5D=" + encoded("Telly Ho!"))
}
internal class PlexLink(val account: PlexAccount, val server: PlexServer, val sections: Set<String>) {
    fun connection(): Connection {
        val settings = JSONObject().put("client", account.access.client).put("account", account.id)
            .put("user", account.name).put("accountToken", account.access.token)
            .put("server", server.id).put("name", server.name).put("endpoints", JSONArray(server.endpoints))
            .put("sections", JSONArray(sections))
        return Connection(server.endpoints.first(), settings.toString(), server.access.token)
    }

    companion object {
        fun read(connection: Connection): PlexLink {
            val obj = JSONObject(connection.username)
            val client = obj.getString("client")
            val account = PlexAccount(obj.getString("account"), obj.optString("user"), PlexAccess(client, obj.getString("accountToken")))
            val urls = obj.getJSONArray("endpoints").let { list -> List(list.length()) { list.getString(it) } }
            val server = PlexServer(obj.getString("server"), obj.getString("name"), urls, PlexAccess(client, connection.password))
            val sections = obj.getJSONArray("sections").let { list -> List(list.length()) { list.getString(it) }.toSet() }
            require(serverKey.matches(client) && serverKey.matches(account.id) && serverKey.matches(server.id))
            require(account.access.token.isHeaderValue() && server.access.token.isHeaderValue())
            require(urls.size in 1..12 && urls.first() == connection.address && urls.all(::securePlexOrigin))
            require(sections.isNotEmpty() && sections.all(plexNumber::matches))
            return PlexLink(account, server, sections)
        }
    }
}

internal fun requireValidPlexConnection(connection: Connection) {
    require(connection.userAgent.isEmpty() && connection.epg.isEmpty())
    PlexLink.read(connection)
}
internal fun samePlexIdentity(first: Connection, second: Connection): Boolean {
    val a = PlexLink.read(first)
    val b = PlexLink.read(second)
    return a.account.id == b.account.id && a.server.id == b.server.id
}

internal fun plexServers(rows: JSONArray, client: String): List<PlexServer> = buildList {
    for (index in 0 until rows.length()) {
        val row = rows.getJSONObject(index)
        if ("server" !in row.text("provides").split(',')) continue
        val id = row.text("clientIdentifier")
        val token = row.text("accessToken")
        if (!serverKey.matches(id) || !token.isHeaderValue()) continue
        val connections = row.optJSONArray("connections") ?: continue
        val endpoints = List(connections.length()) { connections.getJSONObject(it) }
            .sortedBy { when { it.optBoolean("relay") -> 2; it.optBoolean("local") -> 0; else -> 1 } }
            .map { it.text("uri").trimEnd('/') }.filter(::securePlexOrigin).distinct().take(12)
        if (endpoints.isNotEmpty()) add(PlexServer(id, row.text("name").take(90).ifBlank { "Plex" }, endpoints, PlexAccess(client, token),
            row.plexFlag("owned") == true, row.text("ownerId"), row.plexFlag("home") == true))
    }
}

internal fun plexRequest(url: String, access: PlexAccess, method: String = "GET", probe: Boolean = false): HttpURLConnection {
    require(serverKey.matches(access.client) && (access.token.isEmpty() || access.token.isHeaderValue()))
    val endpoint = URI(url)
    require(endpoint.scheme == "https" && (endpoint.rawAuthority in listOf("plex.tv", "clients.plex.tv") ||
        securePlexOrigin("https://" + endpoint.rawAuthority)))
    return (URL(url).openConnection() as HttpURLConnection).apply {
        instanceFollowRedirects = false
        useCaches = false
        requestMethod = method
        connectTimeout = if (probe) 2300 else 10_000
        readTimeout = if (probe) 3500 else 24_000
        setRequestProperty("Accept", "application/json")
        setRequestProperty("X-Plex-Client-Identifier", access.client)
        setRequestProperty("X-Plex-Product", "Telly Ho!")
        setRequestProperty("X-Plex-Version", BuildConfig.VERSION_NAME)
        setRequestProperty("X-Plex-Platform", "Android")
        setRequestProperty("X-Plex-Device", if (BuildConfig.IS_FIRE_TV) "Fire TV" else "Android")
        if (access.token.isNotEmpty()) setRequestProperty("X-Plex-Token", access.token)
        if (method == "POST") {
            doOutput = true
            setFixedLengthStreamingMode(0)
        }
    }
}

internal fun HttpURLConnection.plexSuccess() {
    val code = responseCode
    if (code !in 200..299) throw PlexFailure(when (code) {
        401, 403, 498 -> "Plex denied access. Refresh your provider or sign in again."
        404 -> "This Plex item is no longer available. Refresh the library."
        429 -> "Plex is busy. Please try again in a moment."
        else -> PlexOffline
    }, code)
}

internal class PlexTransport(private val request: (String, PlexAccess, String, Boolean) -> ByteArray = ::fetchPlex) {
    operator fun invoke(url: String, access: PlexAccess, method: String = "GET", probe: Boolean = false) =
        request(url, access, method, probe)
}

private fun fetchPlex(url: String, access: PlexAccess, method: String, probe: Boolean): ByteArray {
    val request = plexRequest(url, access, method, probe)
    try {
        if (method == "POST") request.outputStream.close()
        request.plexSuccess()
        val stream = if (request.contentEncoding.equals("gzip", true)) GZIPInputStream(request.inputStream) else request.inputStream
        return stream.use { input ->
            val result = ByteArrayOutputStream()
            val data = ByteArray(16_384)
            while (true) {
                val read = input.read(data)
                if (read == -1) break
                if (result.size() + read > 8 * 1024 * 1024) throw PlexFailure(PlexInvalid)
                result.write(data, 0, read)
            }
            result.toByteArray()
        }
    } finally { request.disconnect() }
}

internal class PlexCloud(private val client: String, private val fetch: PlexTransport = PlexTransport()) {
    private val device = PlexAccess(client, "")
    fun pin(manual: Boolean): PlexPin {
        val result = JSONObject(fetch("https://plex.tv/api/v2/pins?strong=" + !manual, device, "POST").decodeToString())
        val id = result.text("id")
        val code = result.text("code")
        if (!plexNumber.matches(id) || !serverKey.matches(code)) throw PlexFailure(PlexInvalid)
        return PlexPin(id, code, result.optInt("expiresIn", if (manual) 300 else 900).coerceIn(15, 1800))
    }
    fun poll(pin: PlexPin): PlexAccount? {
        val response = JSONObject(fetch("https://plex.tv/api/v2/pins/" + pin.id, device).decodeToString())
        val token = response.text("authToken")
        if (token.isBlank()) return null
        return account(PlexAccess(client, token))
    }

    fun account(access: PlexAccess): PlexAccount {
        if (access.client != client || !access.token.isHeaderValue()) throw PlexFailure(PlexInvalid)
        val account = JSONObject(fetch("https://plex.tv/api/v2/user", access).decodeToString())
        val id = account.text("id")
        if (!serverKey.matches(id)) throw PlexFailure(PlexInvalid)
        return PlexAccount(id, account.text("title").ifBlank { account.text("username") }.take(60), access,
            if (account.plexFlag("restricted") == true || account.optInt("homeSize") > 1) true else account.plexFlag("home"),
            account.plexFlag("protected") == true)
    }

    fun profiles(account: PlexAccount): List<PlexProfile> {
        if (account.home == false && !account.pinProtected) {
            return listOf(PlexProfile(account.id, "", account.name, false, false, false))
        }
        val response = JSONObject(fetch("https://clients.plex.tv/api/v2/home/users", account.access).decodeToString())
        val users = response.optJSONArray("users") ?: throw PlexFailure(PlexInvalid)
        val profiles = buildList {
            for (index in 0 until users.length()) {
                val row = users.getJSONObject(index)
                if (row.plexFlag("guest") == true && response.plexFlag("guestEnabled") != true) continue
                val id = row.text("id")
                val uuid = row.text("uuid")
                val name = row.text("title").ifBlank { row.text("username") }.ifBlank { row.text("friendlyName") }
                if (!plexNumber.matches(id) || !serverKey.matches(uuid) || name.isBlank()) continue
                val locked = row.plexFlag("protected") == true || (id == account.id && account.pinProtected)
                add(PlexProfile(id, uuid, name.take(60), locked, row.plexFlag("restricted") == true,
                    row.plexFlag("admin") == true, response.plexFlag("subscription")))
            }
        }
        if (profiles.isEmpty()) throw PlexFailure("Plex didn’t return any Home profiles. Check your account and try again.")
        return profiles
    }

    fun selectProfile(signedIn: PlexAccount, profile: PlexProfile, pin: String): PlexAccount {
        if (profile.uuid.isBlank()) {
            if (signedIn.home != false || signedIn.pinProtected || profile.id != signedIn.id || profile.locked) throw PlexFailure(PlexInvalid)
            return signedIn
        }
        if (!serverKey.matches(profile.uuid) || !plexNumber.matches(profile.id)) throw PlexFailure(PlexInvalid)
        if (profile.locked && !pin.matches(Regex("[0-9]{4}"))) throw PlexFailure("Enter the four-digit Plex PIN.")
        // A browser approval identifies an account. Only the selected profile's token may discover servers.
        val url = "https://clients.plex.tv/api/v2/home/users/" + profile.uuid + "/switch?includeSubscriptions=1" +
            if (profile.locked) "&pin=" + pin else ""
        val switched = try {
            JSONObject(fetch(url, signedIn.access, "POST").decodeToString())
        } catch (failure: PlexFailure) {
            throw when (failure.status) {
                401, 403 -> PlexFailure(if (profile.locked) "Plex didn’t accept that PIN. Try again or sign in again."
                    else "Plex didn’t allow this profile. Check its PIN settings and sign in again.", failure.status)
                else -> failure
            }
        }
        val result = account(PlexAccess(client, switched.text("authToken")))
        if (result.id != profile.id) throw PlexFailure("Plex returned a different profile. Please sign in again.")
        return result
    }

    fun servers(account: PlexAccount): List<PlexServer> {
        val data = try {
            fetch("https://clients.plex.tv/api/v2/resources?includeHttps=1&includeRelay=1&includeIPv6=1", account.access)
        } catch (failure: PlexFailure) {
            if (failure.status in listOf(401, 498)) throw PlexFailure(PlexSignInAgain, failure.status, revoked = true)
            throw failure
        }
        return plexServers(JSONArray(data.decodeToString()), client)
    }
}

internal class PlexSession(val server: PlexServer, val base: String, private val fetch: PlexTransport) {
    init { require(base in server.endpoints && securePlexOrigin(base)) }
    fun container(path: String): JSONObject = JSONObject(fetch(base + path, server.access).decodeToString()).getJSONObject("MediaContainer")
    fun image(path: String): ByteArray {
        require(plexArtPath.matches(path))
        return fetch(base + "/photo/:/transcode?width=456&height=684&minSize=1&upscale=0&url=" + encoded(path), server.access)
    }
    fun progress(path: String) { fetch(base + path, server.access) }
    fun libraries(): List<PlexLibrary> {
        val container = container("/library/sections")
        val rows = container.optJSONArray("Directory") ?: if (container.optInt("size", -1) == 0) JSONArray() else throw PlexFailure(PlexInvalid)
        return List(rows.length()) { rows.getJSONObject(it) }.mapNotNull { row ->
            val id = row.text("key")
            if (row.text("type") !in setOf("movie", "show") || !plexNumber.matches(id)) null
            else PlexLibrary(id, row.text("title").take(120), row.text("type"), plexDownloadPermission(row))
        }
    }
    companion object {
        fun connect(server: PlexServer, fetch: PlexTransport = PlexTransport()): PlexSession {
            for (origin in server.endpoints) {
                try {
                    val identity = JSONObject(fetch(origin + "/identity", PlexAccess(server.access.client, ""), probe = true).decodeToString())
                    if (identity.getJSONObject("MediaContainer").text("machineIdentifier") == server.id) return PlexSession(server, origin, fetch)
                } catch (_: IOException) { continue }
                catch (_: org.json.JSONException) { continue }
            }
            throw PlexFailure(PlexOffline)
        }
    }
}
