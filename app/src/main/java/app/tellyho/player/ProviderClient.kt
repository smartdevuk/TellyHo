package app.tellyho.player

import android.util.JsonReader
import android.util.JsonToken
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.BufferedInputStream
import java.net.HttpURLConnection
import java.nio.ByteBuffer
import java.time.ZoneId
import java.util.Base64
import java.util.zip.GZIPInputStream

internal const val MAX_PROVIDER_FILE_BYTES = 512L * 1024 * 1024
private const val FREE_SPACE_RESERVE = 128L * 1024 * 1024
private const val DISK_CHECK_INTERVAL = 8L * 1024 * 1024
internal class InsufficientImportSpace : IOException("Free some phone storage before refreshing. Your existing library has been kept.")

class ProviderClient(private val cache: File, userAgent: String = "", checkActive: () -> Unit = {}) {
    private val http = ProviderHttp(userAgent, checkActive)
    fun download(url: String, maxBytes: Long = MAX_PROVIDER_FILE_BYTES): File {
        val file = File.createTempFile("provider-", ".tmp", cache)
        try {
            http.read(url) { request ->
                val declaredLength = request.contentLengthLong
                if (declaredLength > maxBytes) throw ProviderRequestException("The provider file is too large. The previous library has been kept.")
                requireCacheSpace(declaredLength.coerceAtLeast(0))
                wire(request, maxBytes).use { wire -> decoded(wire, request).use { input ->
                    file.outputStream().use { output ->
                        val buffer = ByteArray(65_536)
                        var total = 0L
                        var nextDiskCheck = DISK_CHECK_INTERVAL
                        while (true) {
                            http.active()
                            val size = try { input.read(buffer) } catch (error: IOException) { throw ProviderHttp.networkFailure(error) }
                            if (size < 0) break
                            total += size
                            if (total > maxBytes) throw ProviderRequestException("The expanded provider file is too large. The previous library has been kept.")
                            if (total >= nextDiskCheck) {
                                requireCacheSpace(size.toLong())
                                nextDiskCheck = total + DISK_CHECK_INTERVAL
                            }
                            try { output.write(buffer, 0, size) } catch (_: IOException) { throw InsufficientImportSpace() }
                        }
                    }
                    wire.verifyComplete()
                } }
            }
            return file
        } catch (error: Exception) { file.delete(); throw error }
    }
    private fun requireCacheSpace(bytesToWrite: Long) {
        if (cache.usableSpace < FREE_SPACE_RESERVE + bytesToWrite) throw InsufficientImportSpace()
    }
    fun json(url: String): JSONObject {
        val path = download(url, 16_777_216)
        try { return JSONObject(path.readText().removePrefix("\uFEFF")) }
        catch (_: org.json.JSONException) { throw ProviderRequestException("The provider returned invalid account or programme data. Try again later.") }
        finally { path.delete() }
    }
    fun readGuide(url: String, read: (InputStream) -> Unit) {
        val request = http.open(url)
        try {
            if (request.contentLengthLong > MAX_PROVIDER_FILE_BYTES) throw ProviderRequestException("The guide exceeds 512 MiB. The previous guide has been kept.")
            wire(request, MAX_PROVIDER_FILE_BYTES).use { wire ->
                decoded(wire, request).use(read)
                wire.verifyComplete()
            }
        } finally { request.disconnect() }
    }
    private fun wire(request: HttpURLConnection, maximumBytes: Long): ProviderWireInput {
        val input = try { request.inputStream } catch (error: IOException) { throw ProviderHttp.networkFailure(error) }
        return ProviderWireInput(input, request.contentLengthLong, maximumBytes, http::active)
    }
    private fun decoded(wire: InputStream, request: HttpURLConnection): InputStream {
        val encoding = request.contentEncoding.orEmpty().trim()
        if (encoding.isNotBlank() && !encoding.equals("gzip", true) && !encoding.equals("identity", true)) {
            throw ProviderRequestException("The provider used unsupported file compression. Ask the provider for a standard playlist or guide feed.")
        }
        val buffered = BufferedInputStream(wire, 65_536)
        buffered.mark(2)
        val gzip = buffered.read() == 0x1f && buffered.read() == 0x8b
        buffered.reset()
        val decoded = if (gzip) try { BufferedInputStream(GZIPInputStream(buffered, 65_536), 65_536) }
            catch (error: IOException) { throw ProviderHttp.networkFailure(error) } else buffered
        decoded.mark(512)
        val preview = ByteArray(512)
        val count = try { decoded.read(preview) } catch (error: IOException) { throw ProviderHttp.networkFailure(error) }
        decoded.reset()
        val prefix = if (count > 0) String(preview, 0, count, Charsets.UTF_8).trimStart('\uFEFF', ' ', '\r', '\n', '\t').lowercase() else ""
        if (prefix.startsWith("<!doctype html") || prefix.startsWith("<html") || prefix.startsWith("<head") || prefix.startsWith("<body")) {
            throw ProviderRequestException("The provider returned a web page instead of playlist data. Check the address or ask the provider about browser verification.")
        }
        return ProviderWireInput(decoded, -1, MAX_PROVIDER_FILE_BYTES, http::active)
    }
    fun channelGuide(connection: Connection, channel: Channel, now: Long): List<Programme> {
        val url = connection.endpoint("get_simple_data_table", mapOf("stream_id" to channel.key))
        val rows = json(url).optJSONArray("epg_listings") ?: return emptyList()
        val earliest = now - channel.catchupDays.coerceIn(2, 30) * 86_400_000L
        return buildList {
            for (index in 0 until rows.length()) {
                val row = rows.optJSONObject(index) ?: continue
                val epg = row.optString("channel_id")
                if (epg.isNotBlank() && !epg.equals(channel.epg, ignoreCase = true)) continue
                val start = row.optLong("start_timestamp")
                val end = row.optLong("stop_timestamp", row.optLong("end_timestamp"))
                if (start <= 0 || end <= start || end > 253402300799L || end * 1000 <= earliest) continue
                val title = guideText(row.optString("title")).take(255)
                if (title.isNotBlank()) add(Programme(channel.sourceId, channel.epg, title, start * 1000, end * 1000,
                    guideText(row.optString("description")).take(4096)))
            }
        }
    }
    private fun guideText(value: String): String {
        if (value.isBlank() || value == "null") return ""
        return runCatching {
            val bytes = Base64.getDecoder().decode(value.trim())
            Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString()
        }.getOrDefault(value)
    }
    fun authenticate(connection: Connection): String {
        val response = json(connection.endpoint())
        val account = response.optJSONObject("user_info")
        if (account?.optInt("auth") != 1) throw ProviderRequestException("The provider rejected the username or password. Check the saved connection details.")
        when (account.optString("status").lowercase()) {
            "expired" -> throw ProviderRequestException("The provider account has expired. Check the subscription with the provider.")
            "disabled", "banned" -> throw ProviderRequestException("The provider account is disabled. Contact the provider to restore access.")
        }
        return response.optJSONObject("server_info")?.optString("timezone")?.takeIf { runCatching { ZoneId.of(it) }.isSuccess } ?: "UTC"
    }
    private fun categories(connection: Connection, action: String): Map<String, String> {
        val file = download(connection.endpoint(action), 8_388_608)
        try {
            val array = JSONArray(file.readText())
            return (0 until array.length()).mapNotNull { array.optJSONObject(it)?.let { row -> row.optString("category_id") to row.optString("category_name") } }.toMap()
        } finally { file.delete() }
    }
    private fun jsonValue(reader: JsonReader, depth: Int = 0): Any? {
        require(depth < 20) { "The provider returned an invalid catalogue." }
        return when (reader.peek()) {
            JsonToken.BEGIN_OBJECT -> JSONObject().apply {
                reader.beginObject()
                while (reader.hasNext()) put(reader.nextName(), jsonValue(reader, depth + 1) ?: JSONObject.NULL)
                reader.endObject()
            }
            JsonToken.BEGIN_ARRAY -> JSONArray().apply { reader.beginArray(); while (reader.hasNext()) put(jsonValue(reader, depth + 1)); reader.endArray() }
            JsonToken.NULL -> { reader.nextNull(); null }
            JsonToken.BOOLEAN -> reader.nextBoolean()
            else -> reader.nextString()
        }
    }
    fun catalogue(source: Source, connection: Connection, emit: (Channel) -> Unit) {
        listOf("live", "movie", "series").forEach { type -> catalogueSection(source, connection, type, emit) }
    }
    fun catalogueSection(source: Source, connection: Connection, type: String, emit: (Channel) -> Unit) {
        val (categoryAction, action) = when (type) {
            "live" -> "get_live_categories" to "get_live_streams"
            "movie" -> "get_vod_categories" to "get_vod_streams"
            "series" -> "get_series_categories" to "get_series"
            else -> throw IllegalArgumentException("Unknown catalogue section.")
        }
        val groups = categories(connection, categoryAction)
        val file = download(connection.endpoint(action))
        try { JsonReader(file.reader()).use { reader ->
            require(reader.peek() == JsonToken.BEGIN_ARRAY) { "The provider returned an incomplete catalogue. Your existing library has been kept." }
            reader.beginArray()
            var order = 0
            while (reader.hasNext()) {
                val row = jsonValue(reader) as? JSONObject ?: continue
                val key = row.optString(if (type == "series") "series_id" else "stream_id")
                if (key.isBlank()) continue
                val extension = row.optString("container_extension", "mp4").takeIf { it.matches(Regex("[a-zA-Z0-9]{1,8}")) } ?: "mp4"
                emit(Channel(sourceId = source.id, key = key, type = type, name = row.optString("name", "Unnamed").take(255),
                    category = groups[row.optString("category_id")] ?: "Uncategorised", epg = row.optString("epg_channel_id").takeUnless { it == "null" }.orEmpty(),
                    logo = row.optString("stream_icon", row.optString("cover")).takeUnless { it == "null" }.orEmpty(), description = row.optString("plot").takeUnless { it == "null" }.orEmpty(), extension = extension,
                    catchupDays = if (type == "live" && row.optInt("tv_archive") == 1) row.optInt("tv_archive_duration").coerceIn(0, 30) else 0,
                    order = order++, added = (row.optLong("added", row.optLong("last_modified"))).coerceAtLeast(0) * 1000,
                    year = row.optString("year"), genres = genre(row.optString("genre"))).withProviderIds(row))
            }
            reader.endArray()
            require(reader.peek() == JsonToken.END_DOCUMENT) { "The provider returned an invalid catalogue section. Your existing library has been kept." }
        } } finally { file.delete() }
    }
    private fun genre(value: String): String = value.split(Regex("[,/|]")).map(String::trim).filter { it.isNotBlank() && it != "null" }.distinct().joinToString("|")
    // Series info often precedes a large episode list. Stop at the end of the title metadata.
    internal fun posterInfo(item: Channel, connection: Connection): Channel {
        val endpoint = when (item.type) {
            "series" -> connection.endpoint("get_series_info", mapOf("series_id" to item.key))
            "movie" -> connection.endpoint("get_vod_info", mapOf("vod_id" to item.key))
            else -> return item
        }
        val limit = 256 * 1024L
        val request = http.openPosterInfo(endpoint)
        try {
            wire(request, limit).use { wire ->
                val bounded = ProviderWireInput(decoded(wire, request), -1, limit, http::active)
                JsonReader(bounded.reader()).use { reader ->
                    reader.beginObject()
                    while (reader.hasNext()) {
                        if (reader.nextName() == "info" && reader.peek() == JsonToken.BEGIN_OBJECT) {
                            return item.withProviderIds(jsonValue(reader) as JSONObject)
                        }
                        reader.skipValue()
                    }
                }
            }
            return item
        } finally { request.disconnect() }
    }
    fun episodes(parent: Channel, connection: Connection, keys: Map<String, String>, metadata: (Channel) -> Unit = {}): List<Channel> {
        val data = json(connection.endpoint("get_series_info", mapOf("series_id" to parent.key)))
        data.optJSONObject("info")?.let { metadata(parent.withProviderIds(it)) }
        val seasons = data.optJSONObject("episodes") ?: return emptyList()
        return buildList {
            seasons.keys().forEach { season ->
                val episodes = seasons.optJSONArray(season) ?: return@forEach
                for (index in 0 until episodes.length()) {
                    val row = episodes.optJSONObject(index) ?: continue
                    val key = row.optString("id")
                    if (key.isBlank()) continue
                    val info = row.optJSONObject("info") ?: JSONObject()
                    add(Channel(id = keys["episode:$key"] ?: newId(), sourceId = parent.sourceId, key = key, type = "episode", name = row.optString("title", "Episode"), category = parent.category,
                        logo = info.optString("movie_image").takeIf { it.startsWith("http") } ?: parent.logo, description = info.optString("plot"),
                        extension = row.optString("container_extension", "mp4").takeIf { it.matches(Regex("[a-zA-Z0-9]{1,8}")) } ?: "mp4", parentId = parent.id,
                        season = season.toIntOrNull() ?: 0, episode = row.optInt("episode_num", index + 1), duration = info.optLong("duration_secs").coerceAtLeast(0) * 1000, order = index).withProviderIds(info))
                }
            }
        }
    }
    fun filmDetails(item: Channel, connection: Connection): Channel {
        val info = json(connection.endpoint("get_vod_info", mapOf("vod_id" to item.key))).optJSONObject("info") ?: return item
        return item.copy(description = info.optString("plot").ifBlank { item.description }, duration = info.optLong("duration_secs").takeIf { it > 0 }?.times(1000) ?: item.duration,
            genres = genre(info.optString("genre")).ifBlank { item.genres }, year = info.optString("releasedate").take(4).ifBlank { item.year }).withProviderIds(info)
    }
}
