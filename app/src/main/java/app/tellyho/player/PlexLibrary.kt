package app.tellyho.player

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.SystemClock
import android.util.LruCache
import kotlinx.coroutines.CancellationException
import java.io.IOException
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

internal fun plexId(sourceId: String, kind: String, key: String): String =
    UUID.nameUUIDFromBytes("plex:$sourceId:$kind:$key".toByteArray(Charsets.UTF_8)).toString()

internal class PlexLibraryClient(private val repository: LibraryRepository, private val transport: PlexTransport) {
    private val store = repository.store
    private val sync get() = repository.preferences.getBoolean("syncPlex", false)
    private class Active(val session: PlexSession, val until: Long)
    private val sessions = ConcurrentHashMap<String, Active>()
    private val connectionLock = Any()
    private val linkLock = Any()
    private val progressLock = Any()
    private val posters = object : LruCache<String, Bitmap>(12 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Bitmap) = value.allocationByteCount
    }
    // Resolve the profile and its libraries before replacing anything. Never reuse one user's
    // source ID for another user, even on the same server with identical rating keys.
    fun changeProfile(id: String, connection: Connection): String {
        val link = PlexLink.read(connection)
        val result = synchronized(linkLock) {
            val source = store.source(id)
            if (source?.type != "plex" || source.status == "syncing") {
                throw PlexFailure("Plex has changed or is updating. Reopen Switch user when it’s ready.")
            }
            val old = saved(id)
            val same = old.account.id == link.account.id && old.server.id == link.server.id
            val target = if (same) id else newId()
            store.transaction {
                if (!same) store.deleteSource(id)
                store.saveSource(target, link.server.name, "plex", connection)
            }
            sessions.remove(id)
            posters.evictAll()
            if (!same) repository.preferences.edit().remove("syncPlex").remove("plexDenied.$id").apply()
            target
        }
        repository.changed()
        return result
    }

    fun forget(id: String) {
        synchronized(linkLock) {
            if (store.source(id)?.type != "plex") return
            store.deleteSource(id)
            sessions.remove(id)
            posters.evictAll()
            repository.preferences.edit().remove("syncPlex").remove("plexDenied.$id").apply()
        }
        repository.changed()
    }
    private fun saved(id: String): PlexLink {
        if (store.source(id)?.type != "plex") throw PlexFailure(PlexSignInAgain)
        return PlexLink.read(store.connection(id))
    }
    private fun remember(id: String, session: PlexSession): PlexSession {
        synchronized(linkLock) {
            if (store.source(id)?.type != "plex") throw PlexFailure(PlexSignInAgain)
            sessions[id] = Active(session, SystemClock.elapsedRealtime() + 300_000)
        }
        return session
    }

    fun session(id: String): PlexSession {
        fun current() = sessions[id]?.takeIf { it.until > SystemClock.elapsedRealtime() }?.session
        current()?.let { return it }
        return synchronized(connectionLock) {
            current() ?: remember(id, PlexSession.connect(saved(id).server, transport))
        }
    }

    fun discardSession(id: String) { sessions.remove(id) }

    fun download(item: OfflineItem, onAuthorized: (String) -> Unit) =
        PlexDownload(item, { saved(item.sourceId) }, transport) { section ->
            val key = "plexDenied." + item.sourceId
            val denied = repository.preferences.getStringSet(key, emptySet()).orEmpty()
            if (section in denied) repository.preferences.edit().putStringSet(key, denied - section).apply()
            onAuthorized(section)
        }

    fun retainsDownload(item: OfflineItem): Boolean = item.plexSection.isBlank() ||
        repository.preferences.getStringSet("plexDenied." + item.sourceId, emptySet())?.contains(item.plexSection) != true

    internal fun updateDownloadAccess(id: String, sections: List<PlexLibrary>) {
        val denied = sections.filter { it.downloadsAllowed == false }.mapTo(mutableSetOf()) { it.id }
        repository.preferences.edit().putStringSet("plexDenied.$id", denied).apply()
    }

    private fun requireAvailable(item: Channel) {
        val stored = store.item(item.id)
        if (stored == null || !stored.available || stored.sourceId != item.sourceId || stored.type != item.type || stored.key != item.key)
            throw PlexFailure("This title is no longer shared with your Plex account. Refresh your library.")
    }
    private inline fun <T> authorised(item: Channel, action: () -> T): T {
        requireAvailable(item)
        try { return action() }
        catch (failure: PlexFailure) {
            if (failure.status in listOf(401, 403, 498)) restrict(item.sourceId, itemRequest = true)
            throw failure
        }
    }

    private fun discover(id: String, name: String): PlexLink {
        val link = saved(id)
        val cloud = PlexCloud(link.account.access.client, transport)
        val choices = try { cloud.servers(link.account) } catch (failure: IOException) {
            if (failure is PlexFailure && failure.revoked) throw failure
            // Plex.tv itself can be offline while the selected home server remains reachable.
            return link
        }
        // A valid resource response without this server must never re-use the previous token.
        val server = choices.firstOrNull { it.id == link.server.id }
            ?: throw PlexFailure("Plex no longer lists this shared server. Refresh again or sign out and reconnect.", 403)
        val refreshed = PlexLink(link.account, server, link.sections)
        synchronized(linkLock) {
            if (store.source(id)?.type != "plex") throw PlexFailure(PlexSignInAgain)
            store.saveSource(id, name, "plex", refreshed.connection())
        }
        return refreshed
    }
    fun refresh(source: Source, active: () -> Unit) {
        val id = source.id
        val link = discover(id, source.name)
        val session = remember(id, PlexSession.connect(link.server, transport))
        active()
        val sections = session.libraries().filter { it.id in link.sections }
        if (sections.isEmpty()) throw PlexFailure("No selected Plex libraries are shared any more. Sign out and choose another library.", 403)
        updateDownloadAccess(id, sections)
        val batch = mutableListOf<Channel>()
        val importedProgress = mutableListOf<Channel>()
        val series = HashMap<String, String>()
        val partiallyWatched = mutableListOf<Pair<String, Long>>()
        val episodeCounts = HashMap<String, Int>()
        val collectHistory = sync
        store.clearStaging(id)
        fun stage() {
            if (batch.isEmpty()) return
            active()
            synchronized(linkLock) {
                if (store.source(id)?.type != "plex") throw PlexFailure(PlexSignInAgain)
                store.stage(batch)
            }
            batch.clear()
        }
        for (section in sections) {
            plexPages("/library/sections/" + section.id + "/all", { active(); session.container(it) }) { row ->
                if (row.text("type") != section.type) throw PlexFailure(PlexInvalid)
                val metadata = plexItem(row, id, section.name)
                val item = metadata.copy(id = plexId(id, metadata.type, metadata.key))
                batch += item
                if (item.type == "series") {
                    val count = row.optInt("leafCount")
                    if (count > 0) episodeCounts[item.id] = count
                    if (collectHistory) {
                        series[item.key] = item.id
                        if (row.optInt("viewedLeafCount") in 1 until count && item.updatedAt > 0) {
                            partiallyWatched += item.id to item.updatedAt
                        }
                    }
                }
                if (collectHistory && item.type == "movie" && item.updatedAt > 0) importedProgress += item
                if (batch.size == 250) stage()
            }
        }
        stage()
        active()
        synchronized(linkLock) {
            if (store.source(id)?.type != "plex") throw PlexFailure(PlexSignInAgain)
            store.commitCatalogue(id)
            posters.evictAll()
            if (collectHistory && sync && importedProgress.isNotEmpty()) store.importPlexProgress(importedProgress)
        }
        val parents = linkedSetOf<String>()
        if (collectHistory && sync && series.isNotEmpty()) {
            // Fetch episodes lazily except for shows already being watched on another Plex client.
            for (section in sections.filter { it.type == "show" }) {
                try {
                    val metadata = session.container("/library/sections/" + section.id + "/all?type=4&inProgress=1&X-Plex-Container-Size=50")
                    val rows = metadata.optJSONArray("Metadata") ?: continue
                    for (i in 0 until rows.length()) {
                        val row = rows.getJSONObject(i)
                        if (row.optLong("viewOffset") > 0) series[row.text("grandparentRatingKey")]?.let { parents += it }
                    }
                } catch (cancelled: CancellationException) { throw cancelled }
                catch (_: Exception) { continue }
            }
            // An episode completed in Plex may have no resume offset.
            for ((parent, _) in partiallyWatched.sortedByDescending { it.second }.take(12)) parents += parent
        }
        val local = store.seriesAwaitingEpisodes(id).filter { parent ->
            val total = episodeCounts[parent.id] ?: return@filter true
            total > android.database.DatabaseUtils.longForQuery(store.readableDatabase,
                "SELECT COUNT(*) FROM items WHERE parentId=? AND available=1", arrayOf(parent.id))
        }.map { it.id }
        for (parentId in (parents.take(12) + local).distinct()) {
            active()
            if (!sync && parentId !in local) continue
            val parent = store.item(parentId)?.takeIf { it.available && it.sourceId == id } ?: continue
            try { loadEpisodes(parent, session, active, extending = parentId !in parents) }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { break }
        }
    }
    fun restrict(id: String, itemRequest: Boolean = false) {
        synchronized(linkLock) {
            val source = store.source(id) ?: return
            // A refresh may already be replacing an expired server token. Let it finish atomically.
            if (source.type != "plex" || (itemRequest && source.status == "syncing")) return
            store.quarantinePlex(id)
            store.sourceState(id, "error", "Plex access needs attention. Refresh the server or sign in again.")
            sessions.remove(id)
            posters.evictAll()
        }
        repository.changed()
    }

    private fun loadEpisodes(parent: Channel, session: PlexSession, active: () -> Unit, extending: Boolean = false) {
        require(plexNumber.matches(parent.key))
        val episodes = mutableListOf<Channel>()
        plexPages("/library/metadata/" + parent.key + "/allLeaves", { active(); session.container(it) }) { row ->
            val item = plexItem(row, parent.sourceId, parent.category, parent)
            episodes += item.copy(id = plexId(parent.sourceId, "episode", item.key))
        }
        active()
        store.saveEpisodes(parent, episodes, extending)
        if (sync) store.importPlexProgress(episodes.filter { it.updatedAt > 0 })
    }
    private fun metadata(item: Channel, session: PlexSession): Channel {
        require(plexNumber.matches(item.key))
        val path = "/library/metadata/" + item.key + "?includeGuids=1"
        val details = session.container(path).getJSONArray("Metadata").getJSONObject(0)
        val fresh = plexItem(details, item.sourceId, item.category).copy(id = item.id)
        if (fresh.type != item.type || fresh.key != item.key) throw PlexFailure(PlexInvalid)
        return fresh
    }
    fun posterInfo(item: Channel): Channel {
        requireAvailable(item)
        return metadata(item, session(item.sourceId))
    }
    fun details(item: Channel, active: () -> Unit): Pair<Channel, List<Channel>> = authorised(item) {
        val session = session(item.sourceId)
        val fresh = metadata(item, session)
        active()
        store.updateDetails(fresh)
        if (fresh.type == "series") loadEpisodes(fresh, session, active)
        else if (sync && fresh.updatedAt > 0) store.importPlexProgress(listOf(fresh))
        repository.changed()
        val stored = store.item(item.id) ?: throw PlexFailure(PlexSignInAgain)
        stored to if (item.type == "series") store.episodes(item.id, combined = false) else emptyList()
    }

    fun playbackUri(item: Channel): String {
        require(plexNumber.matches(item.key) && item.type in setOf("movie", "episode"))
        val source = item.sourceId
        fun resolve(): String {
            val metadata = session(source).container("/library/metadata/" + item.key)
            val part = plexPart(metadata, item.key)
            return "plex-media://" + source + part
        }
        return authorised(item) {
            try { resolve() } catch (failure: IOException) {
                discardSession(source)
                if (failure is PlexFailure) throw failure
                resolve()
            }
        }
    }

    fun artwork(url: String): Bitmap? {
        val uri = android.net.Uri.parse(url)
        val id = uri.host ?: return null
        val path = uri.encodedPath ?: return null
        if (!plexArtPath.matches(path) || store.source(id)?.type != "plex") return null
        posters.get(url)?.let { return it }
        val session = session(id)
        val bytes = session.image(path)
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (bounds.outWidth !in 1..2048 || bounds.outHeight !in 1..2048) return null
        val image = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: return null
        synchronized(linkLock) {
            if (store.source(id)?.type != "plex" || sessions[id]?.session !== session) return null
            posters.put(url, image)
        }
        return image
    }

    fun report(item: Channel, position: Long, duration: Long, complete: Boolean) {
        if (item.type !in setOf("movie", "episode") || !sync || !plexNumber.matches(item.key)) return
        if (!complete && (position <= 0 || duration > 0 && position >= duration)) return
        synchronized(progressLock) {
            if (!sync || store.source(item.sourceId)?.type != "plex" || store.item(item.id)?.available != true) return
            authorised(item) { session(item.sourceId).progress(plexProgressPath(item.key, position.coerceAtLeast(0), complete)) }
        }
    }
}
