package app.tellyho.player

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import org.json.JSONObject

class LibraryStore(context: Context, private val secrets: Secrets, name: String = "tellyho.db") : SQLiteOpenHelper(context, name, null, 5) {
    internal val preferences = context.getSharedPreferences("playback", Context.MODE_PRIVATE)
    init { setWriteAheadLoggingEnabled(true) }
    override fun onConfigure(db: SQLiteDatabase) { db.setForeignKeyConstraintsEnabled(true) }
    override fun onOpen(db: SQLiteDatabase) {
        super.onOpen(db)
        if (BuildConfig.IS_FIRE_TV && !db.isReadOnly) {
            // The guide pages in provider order. Keep the index small by excluding the VOD catalogue.
            db.execSQL("CREATE INDEX IF NOT EXISTS tv_live_order ON items(type,available,sortOrder,id) WHERE type='live' AND available=1")
        }
    }
    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE sources(id TEXT PRIMARY KEY,name TEXT NOT NULL,type TEXT NOT NULL,connection TEXT NOT NULL,timezone TEXT NOT NULL DEFAULT 'UTC',syncedAt INTEGER NOT NULL DEFAULT 0,attemptedAt INTEGER NOT NULL DEFAULT 0,status TEXT NOT NULL DEFAULT 'ready',error TEXT NOT NULL DEFAULT '')")
        val fields = "id TEXT PRIMARY KEY,sourceId TEXT NOT NULL,key TEXT NOT NULL,type TEXT NOT NULL,name TEXT NOT NULL,category TEXT NOT NULL,epg TEXT NOT NULL,logo TEXT NOT NULL,description TEXT NOT NULL,extension TEXT NOT NULL,catchupDays INTEGER NOT NULL,sortOrder INTEGER NOT NULL,added INTEGER NOT NULL,year TEXT NOT NULL,genres TEXT NOT NULL,available INTEGER NOT NULL,parentId TEXT NOT NULL,season INTEGER NOT NULL,episode INTEGER NOT NULL,duration INTEGER NOT NULL,streamCipher TEXT NOT NULL"
        db.execSQL("CREATE TABLE items($fields,FOREIGN KEY(sourceId) REFERENCES sources(id) ON DELETE CASCADE,UNIQUE(sourceId,type,key))")
        db.execSQL("CREATE INDEX item_library ON items(type,available,added)")
        db.execSQL("CREATE INDEX item_guide ON items(sourceId,epg)")
        db.execSQL("CREATE INDEX item_episodes ON items(parentId,season,episode)")
        db.execSQL("CREATE TABLE item_staging($fields)")
        db.execSQL("CREATE TABLE favourites(id TEXT PRIMARY KEY,sourceId TEXT NOT NULL,name TEXT NOT NULL,epg TEXT NOT NULL,preferredKey TEXT NOT NULL,quality TEXT NOT NULL,catchup INTEGER NOT NULL,position INTEGER NOT NULL,itemId TEXT UNIQUE,FOREIGN KEY(sourceId) REFERENCES sources(id) ON DELETE CASCADE,FOREIGN KEY(itemId) REFERENCES items(id) ON DELETE SET NULL)")
        db.execSQL("CREATE TABLE progress(itemId TEXT PRIMARY KEY,position INTEGER NOT NULL,duration INTEGER NOT NULL,updatedAt INTEGER NOT NULL,FOREIGN KEY(itemId) REFERENCES items(id) ON DELETE CASCADE)")
        db.execSQL("CREATE TABLE recent(itemId TEXT PRIMARY KEY,watchedAt INTEGER NOT NULL,FOREIGN KEY(itemId) REFERENCES items(id) ON DELETE CASCADE)")
        val guideFields = "sourceId TEXT NOT NULL,epg TEXT NOT NULL,title TEXT NOT NULL,start INTEGER NOT NULL,end INTEGER NOT NULL,description TEXT NOT NULL,poster TEXT NOT NULL,generation TEXT NOT NULL,PRIMARY KEY(sourceId,epg,start)"
        db.execSQL("CREATE TABLE programmes($guideFields,FOREIGN KEY(sourceId) REFERENCES sources(id) ON DELETE CASCADE)")
        db.execSQL("CREATE INDEX guide_window ON programmes(sourceId,epg,end,start)")
        db.execSQL("CREATE TABLE guide_staging($guideFields)")
        createReminders(db)
        createCatalogueTables(db)
        createRatingsIndex(db)
        createCatchupProgress(db)
    }
    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion < 2) createReminders(db)
        if (oldVersion < 3) createCatchupProgress(db)
        if (oldVersion < 4) createCatalogueTables(db)
        if (oldVersion < 5) createRatingsIndex(db)
    }
    private fun createReminders(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE reminders(id TEXT PRIMARY KEY,sourceId TEXT NOT NULL,itemId TEXT,channelName TEXT NOT NULL,epg TEXT NOT NULL,preferredKey TEXT NOT NULL,title TEXT NOT NULL,start INTEGER NOT NULL,end INTEGER NOT NULL,notifyAt INTEGER NOT NULL,delivered INTEGER NOT NULL DEFAULT 0,dismissed INTEGER NOT NULL DEFAULT 0,shown INTEGER NOT NULL DEFAULT 0,FOREIGN KEY(sourceId) REFERENCES sources(id) ON DELETE CASCADE,FOREIGN KEY(itemId) REFERENCES items(id) ON DELETE SET NULL)")
        db.execSQL("CREATE INDEX reminder_time ON reminders(dismissed,notifyAt)")
    }
    private fun Cursor.reminder() = ProgrammeReminder(string("id"), string("sourceId"), if (isNull(getColumnIndexOrThrow("itemId"))) null else string("itemId"), string("channelName"), string("epg"), string("preferredKey"), string("title"), long("start"), long("end"), long("notifyAt"), long("delivered") == 1L, long("dismissed") == 1L, long("shown") == 1L)
    fun reminders(now: Long = System.currentTimeMillis()): List<ProgrammeReminder> = readableDatabase.rawQuery("SELECT * FROM reminders WHERE dismissed=0 AND end>? ORDER BY start,id", arrayOf(now.toString())).use { cursor -> buildList { while (cursor.moveToNext()) add(cursor.reminder()) } }
    fun reminder(id: String): ProgrammeReminder? = readableDatabase.rawQuery("SELECT * FROM reminders WHERE id=?", arrayOf(id)).use { if (it.moveToFirst()) it.reminder() else null }
    fun saveReminder(channel: Channel, programme: Programme, now: Long = System.currentTimeMillis()): ProgrammeReminder {
        require(channel.type == "live" && channel.available && programme.sourceId == channel.sourceId && programme.epg == channel.epg && programme.start > now && programme.end > programme.start) { "This programme has already started or its channel is unavailable." }
        val id = java.util.UUID.nameUUIDFromBytes("${channel.id}:${programme.start}".toByteArray(Charsets.UTF_8)).toString()
        val values = ContentValues().apply {
            put("id", id); put("sourceId", channel.sourceId); put("itemId", channel.id); put("channelName", channel.name); put("epg", channel.epg); put("preferredKey", channel.key); put("title", programme.title)
            put("start", programme.start); put("end", programme.end); put("notifyAt", (programme.start - 120_000).coerceAtLeast(now + 1000)); put("delivered", 0); put("dismissed", 0); put("shown", 0)
        }
        writableDatabase.insertWithOnConflict("reminders", null, values, SQLiteDatabase.CONFLICT_REPLACE)
        return requireNotNull(reminder(id))
    }
    fun claimReminder(id: String, now: Long = System.currentTimeMillis()): ProgrammeReminder? {
        val updated = writableDatabase.update("reminders", ContentValues().apply { put("delivered", 1) }, "id=? AND delivered=0 AND dismissed=0 AND notifyAt<=? AND end>?", arrayOf(id, now.toString(), now.toString()))
        return if (updated == 1) reminder(id) else null
    }
    fun dismissReminder(id: String) { writableDatabase.update("reminders", ContentValues().apply { put("dismissed", 1); put("shown", 1) }, "id=?", arrayOf(id)) }
    fun showReminder(id: String, shown: Boolean) { writableDatabase.update("reminders", ContentValues().apply { put("shown", if (shown) 1 else 0) }, "id=? AND dismissed=0", arrayOf(id)) }
    fun reminderChannel(reminder: ProgrammeReminder): Channel? {
        val candidates = queryItems("$decorated WHERE i.sourceId=? AND i.type='live' AND i.available=1 AND (i.id=? OR i.epg=? OR i.name=?)", listOf(reminder.sourceId, reminder.itemId.orEmpty(), reminder.epg, reminder.channelName))
        return ChannelMatcher.replacement(Favourite(sourceId = reminder.sourceId, name = reminder.channelName, epg = reminder.epg, preferredKey = reminder.preferredKey, quality = ChannelMatcher.quality(reminder.channelName), catchup = false, order = 0), candidates)
    }
    private fun Cursor.string(column: String): String = getString(getColumnIndexOrThrow(column)).orEmpty()
    private fun Cursor.long(column: String): Long = getLong(getColumnIndexOrThrow(column))
    private fun Cursor.item(): Channel = Channel(string("id"), string("sourceId"), string("key"), string("type"), string("name"), string("category"), string("epg"), string("logo"), string("description"), string("extension"), long("catchupDays").toInt(), long("sortOrder").toInt(), long("added"), string("year"), string("genres"), long("available") == 1L, string("parentId"), long("season").toInt(), long("episode").toInt(), long("duration"), string("streamCipher"),
        getColumnIndex("isFavourite").let { it >= 0 && getInt(it) == 1 }, getColumnIndex("watchPosition").let { if (it >= 0) getLong(it) else 0 }, getColumnIndex("watchDuration").let { if (it >= 0) getLong(it) else 0 },
        string("imdb"), string("tmdb"), string("tvdb"), string("edition"), string("mediaQuality"),
        getColumnIndex("watchUpdated").let { if (it >= 0) getLong(it) else 0 }, long("separated") == 1L,
        matchedId = string("groupId").takeUnless { it == string("id") }.orEmpty(),
        imdbRating = long("imdbRating").toInt(), localRating = getColumnIndex("resolvedScore").let { if (it >= 0) getInt(it) else 0 })
    internal val decoratedColumns = "i.*,$resolvedRating AS resolvedScore,EXISTS(SELECT 1 FROM favourites f WHERE f.itemId=i.id) AS isFavourite,COALESCE(p.position,0) AS watchPosition,COALESCE(p.duration,0) AS watchDuration,COALESCE(p.updatedAt,0) AS watchUpdated"
    private val decorated = "SELECT $decoratedColumns FROM items i LEFT JOIN progress p ON p.itemId=i.id"
    internal fun queryItems(sql: String, args: List<String> = emptyList()): List<Channel> = readableDatabase.rawQuery(sql, args.toTypedArray()).use { cursor -> buildList { while (cursor.moveToNext()) add(cursor.item()) } }
    private fun Cursor.source() = Source(string("id"), string("name"), string("type"), long("syncedAt"), string("status"), string("error"), string("timezone"))
    fun sources(): List<Source> = readableDatabase.rawQuery("SELECT * FROM sources ORDER BY rowid", null).use { cursor -> buildList {
        while (cursor.moveToNext()) add(cursor.source())
    } }
    fun source(id: String): Source? = readableDatabase.rawQuery("SELECT * FROM sources WHERE id=?", arrayOf(id)).use {
        if (it.moveToFirst()) it.source() else null
    }
    fun connection(id: String): Connection = readableDatabase.rawQuery("SELECT connection FROM sources WHERE id=?", arrayOf(id)).use { cursor ->
        require(cursor.moveToFirst()) { "This provider has been removed." }
        val data = JSONObject(secrets.decrypt(cursor.getString(0)))
        Connection(data.getString("address"), data.optString("username"), data.optString("password"), data.optString("epg"), data.optString("userAgent"))
    }
    fun saveSource(id: String, name: String, type: String, connection: Connection) = transaction {
        require(name.isNotBlank() && name.length <= 100 && type in listOf("xtream", "m3u", "plex")) { "Enter a provider name and connection type." }
        val existing = source(id)
        require(existing == null || (type == "plex") == (existing.type == "plex"))
        if (type == "plex") {
            requireValidPlexConnection(connection)
            require(sources().none { it.type == "plex" && it.id != id }) { "Sign out of Plex first." }
            if (existing != null) require(samePlexIdentity(this.connection(id), connection)) { "Sign out of Plex before switching accounts or servers." }
        }
        httpUrl(connection.address)
        if (connection.epg.isNotBlank()) httpUrl(connection.epg)
        if (type == "xtream") require(connection.username.isNotBlank() && connection.password.isNotBlank()) { "Enter the provider username and password." }
        val userAgent = validatedProviderUserAgent(connection.userAgent)
        val data = JSONObject().put("address", connection.address.trimEnd('/')).put("username", connection.username).put("password", connection.password).put("epg", connection.epg).put("userAgent", userAgent)
        val values = ContentValues().apply { put("name", name.trim()); put("type", type); put("connection", secrets.encrypt(data.toString())) }
        if (writableDatabase.update("sources", values, "id=?", arrayOf(id)) == 0) {
            values.put("id", id); writableDatabase.insertOrThrow("sources", null, values)
        }
    }
    fun deleteSource(id: String) = transaction { db ->
        val wasPlex = source(id)?.type == "plex"
        db.delete("sources", "id=?", arrayOf(id))
        db.delete("item_staging", "sourceId=?", arrayOf(id))
        db.delete("guide_staging", "sourceId=?", arrayOf(id))
        db.execSQL("DELETE FROM title_ratings WHERE imdb NOT IN (SELECT imdb FROM items WHERE imdb!='')")
        if (wasPlex) db.execSQL("UPDATE items SET groupId=id WHERE type IN('movie','series') AND groupId<>id")
    }
    internal fun quarantinePlex(id: String) = transaction { db ->
        if (source(id)?.type != "plex") return@transaction
        db.delete("item_staging", "sourceId=?", arrayOf(id))
        db.execSQL("UPDATE items SET available=0 WHERE sourceId=?", arrayOf(id))
        db.execSQL("UPDATE items SET groupId=id WHERE type IN('movie','series') AND groupId<>id")
    }
    internal fun hasAllVersions(item: Channel): Boolean {
        return item.versions.chunked(800).all { batch ->
            val ids = batch.map { it.id }.toTypedArray()
            android.database.DatabaseUtils.longForQuery(readableDatabase,
                "SELECT COUNT(*) FROM items WHERE available=1 AND id IN (${ids.joinToString(",") { "?" }})", ids) == ids.size.toLong()
        }
    }
    fun sourceState(id: String, status: String, error: String = "", syncedAt: Long? = null, timezone: String? = null) {
        val values = ContentValues().apply { put("status", status); put("error", error); if (status == "syncing") put("attemptedAt", System.currentTimeMillis()); if (syncedAt != null) put("syncedAt", syncedAt); if (timezone != null) put("timezone", timezone) }
        writableDatabase.update("sources", values, "id=?", arrayOf(id))
    }
    fun item(id: String): Channel? = queryItems("$decorated WHERE i.id=?", listOf(id)).firstOrNull()
    fun keys(sourceId: String): Map<String, String> = readableDatabase.rawQuery("SELECT id,type,key FROM items WHERE sourceId=?", arrayOf(sourceId)).use { cursor -> buildMap { while (cursor.moveToNext()) put(cursor.getString(1) + ":" + cursor.getString(2), cursor.getString(0)) } }
    private fun values(item: Channel) = ContentValues().apply {
        put("id", item.id); put("sourceId", item.sourceId); put("key", item.key); put("type", item.type); put("name", item.name.take(255)); put("category", item.category.take(255)); put("epg", item.epg.take(255)); put("logo", item.logo.take(4096)); put("description", item.description.take(8192)); put("extension", item.extension); put("catchupDays", item.catchupDays); put("sortOrder", item.order); put("added", item.added); put("year", item.year); put("genres", item.genres); put("available", if (item.available) 1 else 0); put("parentId", item.parentId); put("season", item.season); put("episode", item.episode); put("duration", item.duration); put("streamCipher", item.streamCipher)
        if (item.type != "live") {
            put("groupId", item.id)
            put("imdbRating", item.imdbRating.takeIf { it in 10..100 } ?: 0)
            put("imdb", item.imdb.take(64)); put("tmdb", item.tmdb.take(32)); put("tvdb", item.tvdb.take(32))
            put("edition", item.edition.take(128)); put("mediaQuality", item.quality.take(64))
        }
    }
    internal fun transaction(action: (SQLiteDatabase) -> Unit) {
        val db = writableDatabase
        db.beginTransaction()
        try { action(db); db.setTransactionSuccessful() } finally { db.endTransaction() }
    }
    fun clearStaging(sourceId: String, type: String? = null) {
        require(type == null || type in listOf("live", "movie", "series"))
        writableDatabase.delete("item_staging", if (type == null) "sourceId=?" else "sourceId=? AND type=?",
            if (type == null) arrayOf(sourceId) else arrayOf(sourceId, type))
    }
    fun stage(items: List<Channel>) = transaction { db -> items.forEach { db.insertWithOnConflict("item_staging", null, values(it), SQLiteDatabase.CONFLICT_REPLACE) } }
    fun commitCatalogue(sourceId: String, types: Set<String>? = null) = transaction { db ->
        val plex = source(sourceId)?.type == "plex"
        require(types == null || (types.isNotEmpty() && types.all { it in listOf("live", "movie", "series") }))
        val selection = if (types == null) "sourceId=?" else "sourceId=? AND type IN (${types.joinToString(",") { "?" }})"
        val arguments = (listOf(sourceId) + types.orEmpty()).toTypedArray()
        if (types == null) {
            val incomingLive = android.database.DatabaseUtils.longForQuery(db, "SELECT COUNT(*) FROM item_staging WHERE sourceId=? AND type='live'", arrayOf(sourceId))
            val oldLive = android.database.DatabaseUtils.longForQuery(db, "SELECT COUNT(*) FROM items WHERE sourceId=? AND type='live'", arrayOf(sourceId))
            val total = android.database.DatabaseUtils.longForQuery(db, "SELECT COUNT(*) FROM item_staging WHERE sourceId=?", arrayOf(sourceId))
            require(plex || total > 0 && (oldLive == 0L || incomingLive > 0)) { "The provider returned an incomplete playlist. Your existing library has been kept." }
        } else types.forEach { type ->
            val incoming = android.database.DatabaseUtils.longForQuery(db, "SELECT COUNT(*) FROM item_staging WHERE sourceId=? AND type=?", arrayOf(sourceId, type))
            val previous = android.database.DatabaseUtils.longForQuery(db, "SELECT COUNT(*) FROM items WHERE sourceId=? AND type=?", arrayOf(sourceId, type))
            require(incoming > 0 || (type != "live" && previous == 0L)) { "The provider returned an empty catalogue section. Your existing library has been kept." }
        }
        if (types == null || types.any { it != "live" }) db.keepStagedRatings(selection, arguments)
        db.execSQL("UPDATE items SET available=0 WHERE $selection AND type!='episode'", arguments)
        db.rawQuery("SELECT * FROM item_staging WHERE $selection", arguments).use { cursor ->
            while (cursor.moveToNext()) {
                val channel = cursor.item()
                if (db.update("items", values(channel), "id=?", arrayOf(channel.id)) == 0) db.insertOrThrow("items", null, values(channel))
            }
        }
        if (types == null || "live" in types) {
            val favourites = favourites().filter { it.sourceId == sourceId }
            val candidates = if (BuildConfig.IS_FIRE_TV && favourites.isEmpty()) emptyList()
                else queryItems("SELECT * FROM items WHERE sourceId=? AND type='live' AND available=1", listOf(sourceId))
            val candidatesByName = candidates.groupBy { ChannelMatcher.name(it.name).replace(" ", "") }
            val reserved = favourites.mapNotNull { it.itemId }.toMutableSet()
            favourites.forEach { favourite ->
                favourite.itemId?.let(reserved::remove)
                val replacement = ChannelMatcher.replacement(favourite, candidatesByName[ChannelMatcher.name(favourite.name).replace(" ", "")].orEmpty(), reserved)
                db.update("favourites", ContentValues().apply { if (replacement != null) put("itemId", replacement.id) else putNull("itemId") }, "id=?", arrayOf(favourite.id))
                replacement?.id?.let(reserved::add)
            }
        }
        if (plex) {
            db.execSQL("DELETE FROM items WHERE sourceId=? AND ((type!='episode' AND available=0) OR (type='episode' AND NOT EXISTS(SELECT 1 FROM items parent WHERE parent.id=items.parentId AND parent.available=1)))", arrayOf(sourceId))
        } else {
            db.execSQL("DELETE FROM items WHERE $selection AND available=0 AND id NOT IN(SELECT itemId FROM favourites WHERE itemId IS NOT NULL) AND id NOT IN(SELECT itemId FROM progress) AND id NOT IN(SELECT itemId FROM recent) AND id NOT IN(SELECT itemId FROM saved_titles)", arguments)
        }
        if (types == null || types.any { it != "live" }) rebuildTitleGroups(db, onlyType = types?.singleOrNull())
        db.delete("item_staging", selection, arguments)
    }
    fun saveEpisodes(parent: Channel, episodes: List<Channel>, extending: Boolean = false) = transaction { db ->
        val plex = source(parent.sourceId)?.type == "plex"
        require(episodes.isNotEmpty() || plex) { "No episodes were returned. Try refreshing this series later." }
        require(item(parent.id)?.let { it.available && it.sourceId == parent.sourceId && it.type == "series" } == true)
        require(episodes.all { it.type == "episode" && it.sourceId == parent.sourceId && it.parentId == parent.id })
        if (extending) {
            // An optional background lookup must not replace a good cache with a partial response.
            val incoming = episodes.mapTo(mutableSetOf()) { it.id }
            db.rawQuery("SELECT id FROM items WHERE parentId=? AND available=1", arrayOf(parent.id)).use { cached ->
                if (incoming.size <= cached.count || incoming.size != episodes.size) return@transaction
                while (cached.moveToNext()) if (cached.getString(0) !in incoming) return@transaction
            }
        }
        db.execSQL("UPDATE items SET available=0 WHERE parentId=?", arrayOf(parent.id))
        episodes.forEach { item -> if (db.update("items", values(item), "id=?", arrayOf(item.id)) == 0) db.insertOrThrow("items", null, values(item)) }
        if (plex) db.delete("items", "parentId=? AND available=0", arrayOf(parent.id))
    }
    fun episodes(parentId: String, combined: Boolean = true): List<Channel> {
        val condition = if (combined) "i.parentId IN (SELECT id FROM items WHERE available=1 AND groupId=(SELECT groupId FROM items WHERE id=?))" else "i.parentId=?"
        val episodes = queryItems("$decorated WHERE $condition AND i.available=1 ORDER BY i.season,i.episode,i.sortOrder", listOf(parentId))
        return if (combined) combineEpisodes(episodes) else episodes
    }
    fun updateDetails(item: Channel) = transaction { db ->
        val previous = this.item(item.id) ?: return@transaction
        if (!previous.available || previous.sourceId != item.sourceId) return@transaction
        val refreshed = if (item.sameRatingTitle(previous)) item.copy(
            imdb = item.imdb.ifEmpty { previous.imdb },
            imdbRating = item.imdbRating.takeIf { it > 0 } ?: previous.imdbRating
        ) else item
        db.update("items", values(refreshed).apply { remove("groupId") }, "id=?", arrayOf(item.id))
        if (previous.matchIdentity() != refreshed.matchIdentity()) rebuildTitleGroups(db, item.id, item.type)
    }

    fun library(type: String, search: String = "", category: String = "", sourceId: String = "", genre: String = "", favouritesOnly: Boolean = false, catchupOnly: Boolean = false, limit: Int = 120, sort: LibrarySort = LibrarySort.Recent, collection: String = "", groups: Set<String> = emptySet(), offset: Int = 0, compactLive: Boolean = false): List<Channel> {
        val args = mutableListOf<String>()
        val where = mutableListOf("i.available=1", when {
            type == "all" -> "i.type IN('movie','series')"
            BuildConfig.IS_FIRE_TV && compactLive && type == "live" -> "i.type='live'"
            else -> "i.type=?".also { args.add(type) }
        })
        if (search.isNotBlank()) {
            val term = "%${search.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_")}%"
            if (type == "live") {
                where.add("(i.name LIKE ? ESCAPE '\\' OR EXISTS(SELECT 1 FROM programmes g WHERE g.sourceId=i.sourceId AND g.epg=i.epg AND g.title LIKE ? ESCAPE '\\' AND g.end>? AND g.start<?))")
                args.addAll(listOf(term, term, System.currentTimeMillis().toString(), (System.currentTimeMillis()+5_400_000).toString()))
            } else { where.add("i.name LIKE ? ESCAPE '\\'"); args.add(term) }
        }
        if (groups.isNotEmpty()) {
            // Older Android SQLite versions cap the number of bind parameters at 999.
            val placeholders = if (groups.size <= 900) {
                args.addAll(groups)
                groups.joinToString(",") { "?" }
            } else groups.joinToString(",") { android.database.DatabaseUtils.sqlEscapeString(it) }
            where.add("i.category IN ($placeholders)")
        } else if (category.isNotBlank()) { where.add("i.category=?"); args.add(category) }
        if (sourceId.isNotBlank()) { where.add("i.sourceId=?"); args.add(sourceId) }
        if (genre.isNotBlank()) { where.add("('|' || i.genres || '|') LIKE ? ESCAPE '\\'"); args.add("%|${genre.replace("%", "\\%").replace("_", "\\_")}|%") }
        if (catchupOnly) where.add("i.catchupDays>0")
        // Start with the small saved list and look up each channel by id, even on SQLite without statistics.
        val selection = if (collection.isNotEmpty()) {
            where.add("members.collectionId=?"); args.add(collection)
            "$decorated JOIN collection_members members ON members.itemId=i.id"
        } else if (favouritesOnly) """
            SELECT i.*,1 AS isFavourite,COALESCE(p.position,0) AS watchPosition,COALESCE(p.duration,0) AS watchDuration
            FROM favourites saved CROSS JOIN items i ON i.id=saved.itemId LEFT JOIN progress p ON p.itemId=i.id
        """.trimIndent() else decorated
        val conditions = where.joinToString(" AND ")
        val order = when {
            collection.isNotEmpty() -> "members.position"
            favouritesOnly -> "saved.position,i.sortOrder"
            type == "live" -> "i.sortOrder,i.id"
            sort == LibrarySort.Recent -> "i.added DESC,i.name COLLATE NOCASE,i.id"
            sort == LibrarySort.Rating -> "($posterScore) DESC,i.name COLLATE NOCASE,i.id"
            else -> "i.name COLLATE NOCASE,i.id"
        }
        if (type in listOf("movie", "series", "all") && !favouritesOnly && collection.isEmpty()) {
            val plex = sources().firstOrNull { it.type == "plex" }?.id
            if (plex != null) {
                if (sort == LibrarySort.Rating) return topRatedTitles(conditions, args, limit, sourceId, plex)
                return groupedTitles("SELECT i.groupId FROM items i WHERE $conditions ORDER BY $order", args, limit, sourceId)
            }
        }
        val maximum = if (BuildConfig.IS_FIRE_TV && type == "live") FireTvChannelLimit else 10_000
        val page = " WHERE $conditions ORDER BY $order LIMIT ${limit.coerceIn(1, maximum)} OFFSET ${offset.coerceAtLeast(0)}"
        if (compactLive && type == "live") {
            // The channel browser only needs tuning information and the small logo, even for large groups.
            val join = when {
                collection.isNotEmpty() -> "items i JOIN collection_members members ON members.itemId=i.id"
                favouritesOnly -> "favourites saved CROSS JOIN items i ON i.id=saved.itemId"
                else -> "items i"
            }
            val columns = "i.id,i.sourceId,i.key,i.name,i.category,i.epg,i.logo,i.catchupDays,i.sortOrder,i.streamCipher"
            return readableDatabase.rawQuery("SELECT $columns FROM $join$page", args.toTypedArray()).use { cursor ->
                buildList {
                    while (cursor.moveToNext()) add(Channel(
                        id = cursor.getString(0), sourceId = cursor.getString(1), key = cursor.getString(2),
                        name = cursor.getString(3), category = cursor.getString(4), epg = cursor.getString(5),
                        logo = cursor.getString(6), catchupDays = cursor.getInt(7), order = cursor.getInt(8),
                        streamCipher = cursor.getString(9)
                    ))
                }
            }
        }
        return queryItems("$selection$page", args)
    }
    fun categories(type: String, source: String = ""): List<String> {
        val provider = if (source.isBlank()) "" else " AND sourceId=?"
        val args = if (source.isBlank()) arrayOf(type) else arrayOf(type, source)
        return readableDatabase.rawQuery("SELECT DISTINCT category FROM items WHERE available=1 AND type=?$provider ORDER BY category COLLATE NOCASE", args).use { cursor ->
            buildList { while (cursor.moveToNext()) add(cursor.getString(0)) }
        }
    }
    fun genres(type: String): List<String> = readableDatabase.rawQuery("SELECT DISTINCT genres FROM items WHERE available=1 AND type=? AND genres!=''", arrayOf(type)).use { cursor -> buildSet { while (cursor.moveToNext()) addAll(cursor.getString(0).split('|').filter(String::isNotBlank)) }.sorted() }
    fun favourites(): List<Favourite> = readableDatabase.rawQuery("""
        SELECT f.id AS slotId, f.sourceId AS slotSource, f.name AS slotName, f.epg AS slotEpg,
               f.preferredKey, f.quality, f.catchup, f.position, f.itemId, i.*, 1 AS isFavourite,
               COALESCE(p.position,0) AS watchPosition, COALESCE(p.duration,0) AS watchDuration
        FROM favourites f LEFT JOIN items i ON i.id=f.itemId AND i.available=1
        LEFT JOIN progress p ON p.itemId=i.id ORDER BY f.position,f.rowid
    """.trimIndent(), null).use { cursor -> buildList {
        while (cursor.moveToNext()) {
            val itemId = cursor.getString(cursor.getColumnIndexOrThrow("itemId"))
            val channel = if (cursor.isNull(cursor.getColumnIndexOrThrow("id"))) null else cursor.item()
            add(Favourite(cursor.string("slotId"), cursor.string("slotSource"), cursor.string("slotName"), cursor.string("slotEpg"), cursor.string("preferredKey"), cursor.string("quality"), cursor.long("catchup") == 1L, cursor.long("position").toInt(), itemId, channel))
        }
    } }
    fun toggleFavourite(item: Channel) = transaction { db ->
        val existing = db.rawQuery("SELECT id FROM favourites WHERE itemId=?", arrayOf(item.id)).use { if (it.moveToFirst()) it.getString(0) else null }
        if (existing != null) db.delete("favourites", "id=?", arrayOf(existing)) else appendFavourite(db, item)
    }
    internal fun appendFavourite(db: SQLiteDatabase, item: Channel) {
        val next = android.database.DatabaseUtils.longForQuery(db, "SELECT COALESCE(MAX(position),-1)+1 FROM favourites", null)
        db.insertOrThrow("favourites", null, ContentValues().apply {
            put("id", newId()); put("sourceId", item.sourceId); put("name", item.name); put("epg", item.epg); put("preferredKey", item.key); put("quality", ChannelMatcher.quality(item.name)); put("catchup", if (item.catchupDays > 0) 1 else 0); put("position", next); put("itemId", item.id)
        })
    }
    fun removeFavourite(id: String) { writableDatabase.delete("favourites", "id=?", arrayOf(id)) }
    fun restoreFavourites(profiles: List<Favourite>): Int {
        var restored = 0
        transaction { db ->
            val existing = favourites().toMutableList()
            val candidatesBySource = profiles.map { it.sourceId }.distinct().associateWith { sourceId -> queryItems("SELECT * FROM items WHERE sourceId=? AND type='live' AND available=1", listOf(sourceId)).groupBy { ChannelMatcher.name(it.name).replace(" ", "") } }
            var position = (existing.maxOfOrNull { it.order } ?: -1) + 1
            val reserved = existing.mapNotNull { it.itemId }.toMutableSet()
            profiles.forEach { profile ->
                if (existing.any { it.sourceId == profile.sourceId && it.preferredKey == profile.preferredKey && it.name == profile.name }) return@forEach
                val candidates = candidatesBySource[profile.sourceId]?.get(ChannelMatcher.name(profile.name).replace(" ", "")).orEmpty()
                val match = ChannelMatcher.replacement(profile, candidates, reserved)
                if (match != null && match.id in reserved) return@forEach
                db.insertOrThrow("favourites", null, ContentValues().apply {
                    put("id", newId()); put("sourceId", profile.sourceId); put("name", profile.name); put("epg", profile.epg); put("preferredKey", profile.preferredKey); put("quality", profile.quality); put("catchup", if (profile.catchup) 1 else 0); put("position", position++); if (match != null) put("itemId", match.id) else putNull("itemId")
                })
                match?.id?.let(reserved::add)
                existing.add(profile)
                restored++
            }
        }
        return restored
    }
    fun orderFavourites(ids: List<String>, expected: List<String>? = null) = transaction { db ->
        val current = favourites().map { it.id }
        require((expected == null || current == expected) && ids.distinct().size == ids.size && ids.toSet() == current.toSet()) {
            "Your favourites changed. Reopen this list and try again."
        }
        ids.forEachIndexed { index, id -> db.update("favourites", ContentValues().apply { put("position", index) }, "id=?", arrayOf(id)) }
    }
    fun recent(): List<Channel> = queryItems("$decorated INNER JOIN recent r ON r.itemId=i.id WHERE i.type='live' AND i.available=1 ORDER BY r.watchedAt DESC,r.rowid DESC LIMIT ${if (BuildConfig.IS_FIRE_TV) 21 else 18}")
    fun recordLive(id: String, watchedAt: Long = System.currentTimeMillis()) {
        writableDatabase.execSQL("""
            INSERT OR REPLACE INTO recent(itemId,watchedAt)
            SELECT id,? FROM items WHERE id=? AND type='live' AND available=1
              AND NOT EXISTS(SELECT 1 FROM recent WHERE itemId=items.id AND watchedAt>?)
            """.trimIndent(), arrayOf<Any>(watchedAt, id, watchedAt))
    }
    fun progress(item: Channel, position: Long, duration: Long, updatedAt: Long = System.currentTimeMillis()) {
        if (item.type == "live") return
        writableDatabase.execSQL("""INSERT OR REPLACE INTO progress(itemId,position,duration,updatedAt)
            SELECT id,?,?,? FROM items WHERE id=? AND sourceId=? AND type=? AND key=?
            AND NOT EXISTS(SELECT 1 FROM progress WHERE itemId=items.id AND updatedAt>?)""",
            arrayOf<Any>(position.coerceAtLeast(0), duration.coerceAtLeast(0), updatedAt,
                item.id, item.sourceId, item.type, item.key, updatedAt))
    }
    fun unfinished(): List<Channel> = continueWatching()
    fun clearGuideStaging(sourceId: String) { writableDatabase.delete("guide_staging", "sourceId=?", arrayOf(sourceId)) }
    fun stageGuide(programmes: List<Programme>, generation: String) = transaction { db ->
        db.compileStatement("INSERT OR REPLACE INTO guide_staging(sourceId,epg,title,start,end,description,poster,generation) VALUES(?,?,?,?,?,?,?,?)").use { insert ->
            insert.bindString(8, generation)
            for (programme in programmes) {
                insert.bindString(1, programme.sourceId); insert.bindString(2, programme.epg)
                insert.bindString(3, programme.title); insert.bindLong(4, programme.start); insert.bindLong(5, programme.end)
                insert.bindString(6, programme.description); insert.bindString(7, programme.poster)
                insert.executeInsert()
            }
        }
    }
    fun coversGuideWindow(channel: Channel, start: Long, end: Long): Boolean {
        val args = arrayOf(channel.sourceId, channel.epg, start.toString(), end.toString())
        return readableDatabase.rawQuery("SELECT start,end FROM programmes WHERE sourceId=? AND epg=? AND end>? AND start<? ORDER BY start", args).use { cursor ->
            var coveredUntil = start
            while (cursor.moveToNext() && cursor.getLong(0) <= coveredUntil) {
                coveredUntil = maxOf(coveredUntil, cursor.getLong(1))
                if (coveredUntil >= end) return@use true
            }
            false
        }
    }
    fun supplementGuide(channel: Channel, programmes: List<Programme>) = transaction { db ->
        val active = android.database.DatabaseUtils.longForQuery(db,
            "SELECT EXISTS(SELECT 1 FROM items WHERE id=? AND sourceId=? AND key=? AND epg=? AND available=1)",
            arrayOf(channel.id, channel.sourceId, channel.key, channel.epg))
        if (active == 0L) return@transaction
        // XMLTV supplies artwork and catch-up timings. The channel API fills gaps and may revise its own listings.
        val overlap = "sourceId=? AND epg=? AND start<? AND end>?"
        for (programme in programmes) {
            val window = arrayOf(channel.sourceId, channel.epg, programme.end.toString(), programme.start.toString())
            val hasXml = android.database.DatabaseUtils.longForQuery(db,
                "SELECT EXISTS(SELECT 1 FROM programmes WHERE $overlap AND generation!='channel-api')", window)
            if (hasXml != 0L) continue
            db.delete("programmes", "$overlap AND generation='channel-api'", window)
            db.execSQL("INSERT INTO programmes(sourceId,epg,title,start,end,description,poster,generation) VALUES(?,?,?,?,?,?,?,'channel-api')",
                arrayOf<Any>(channel.sourceId, channel.epg, programme.title, programme.start, programme.end, programme.description, programme.poster))
        }
    }
    fun commitGuide(sourceId: String, generation: String, historyDays: Int, now: Long = System.currentTimeMillis()) = transaction { db ->
        val refresh = arrayOf(sourceId, generation)
        db.rawQuery("SELECT epg,start,end FROM guide_staging WHERE sourceId=? AND generation=? ORDER BY epg,start", refresh).use { cursor ->
            require(cursor.moveToFirst()) { "No matching guide listings were returned. Your previous guide has been kept." }
            // Replace cached listings only where the incoming schedule actually covers that channel and time.
            db.compileStatement("DELETE FROM programmes WHERE sourceId=? AND epg=? AND end>? AND start<?").use { delete ->
                delete.bindString(1, sourceId)
                var epg = cursor.getString(0)
                var start = cursor.getLong(1)
                var end = cursor.getLong(2)
                fun replaceWindow() {
                    delete.bindString(2, epg); delete.bindLong(3, start); delete.bindLong(4, end)
                    delete.executeUpdateDelete()
                }
                while (cursor.moveToNext()) {
                    val nextEpg = cursor.getString(0)
                    val nextStart = cursor.getLong(1)
                    val nextEnd = cursor.getLong(2)
                    if (nextEpg == epg && nextStart <= end) end = maxOf(end, nextEnd)
                    else { replaceWindow(); epg = nextEpg; start = nextStart; end = nextEnd }
                }
                replaceWindow()
            }
        }
        db.execSQL("INSERT OR REPLACE INTO programmes SELECT * FROM guide_staging WHERE sourceId=? AND generation=?", refresh)
        db.delete("programmes", "sourceId=? AND end<?", arrayOf(sourceId, (now - historyDays * 86_400_000L).toString()))
        db.delete("guide_staging", "sourceId=? AND generation=?", refresh)
    }
    fun epgIds(sourceId: String): Set<String> = readableDatabase.rawQuery("SELECT DISTINCT epg FROM items WHERE sourceId=? AND available=1 AND type='live' AND epg!=''", arrayOf(sourceId)).use { cursor -> buildSet { while (cursor.moveToNext()) add(cursor.getString(0)) } }
    fun guideHistoryDays(sourceId: String): Int = android.database.DatabaseUtils.longForQuery(readableDatabase,
        "SELECT COALESCE(MAX(catchupDays),2) FROM items WHERE sourceId=? AND available=1 AND type='live'", arrayOf(sourceId)).toInt().coerceIn(2, 30)
    fun latestGuideEnd(sourceId: String): Long = android.database.DatabaseUtils.longForQuery(readableDatabase, """
        SELECT COALESCE(MAX((SELECT MAX(p.end) FROM programmes p WHERE p.sourceId=?1 AND p.epg=channels.epg)),0)
        FROM (SELECT DISTINCT epg FROM items WHERE sourceId=?1 AND type='live' AND available=1 AND epg!='') channels
        """.trimIndent(), arrayOf(sourceId))
    fun guide(channels: List<Channel>, start: Long, end: Long): Map<String, List<Programme>> {
        val schedules = mutableMapOf<String, MutableList<Programme>>()
        val sources = channels.filter { it.epg.isNotBlank() }.groupBy({ it.sourceId }, { it.epg })
        for ((sourceId, ids) in sources) {
            // Older Fire OS SQLite builds allow 999 bind parameters per statement.
            for (batch in ids.distinct().chunked(900)) {
                val placeholders = batch.joinToString(",") { "?" }
                val sql = "SELECT epg,title,start,end,description,poster FROM programmes WHERE sourceId=? AND start<? AND end>? AND epg IN ($placeholders) ORDER BY epg,start"
                val args = listOf(sourceId, end.toString(), start.toString()) + batch
                readableDatabase.rawQuery(sql, args.toTypedArray()).use { cursor ->
                    while (cursor.moveToNext()) {
                        val epg = cursor.getString(0)
                        schedules.getOrPut("$sourceId:$epg") { mutableListOf() }.add(
                            Programme(sourceId, epg, cursor.getString(1), cursor.getLong(2), cursor.getLong(3), cursor.getString(4), cursor.getString(5))
                        )
                    }
                }
            }
        }
        return schedules
    }
    fun programmeSearch(term: String, scope: String, now: Long = System.currentTimeMillis()): List<Pair<Programme, Channel>> {
        val archive = "g.end<=?2 AND g.start>=?2-(MIN(i.catchupDays,30)*86400000) AND i.catchupDays>0"
        val followed = "g.title COLLATE NOCASE IN (SELECT title FROM follows)"
        val where = when (scope) {
            "catchup" -> archive
            "past" -> "g.end<=?2 AND g.start>=?2-2592000000"
            "upcoming" -> "g.start>?2"
            "all" -> "(g.end>?2 OR ($archive))"
            "following" -> "$followed AND (g.end>?2 OR ($archive))"
            "follow-future" -> "$followed AND g.start>?2"
            else -> "g.end>?2 AND g.start<?2+5400000"
        }
        val escaped = "%${term.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_")}%"
        val order = when (scope) {
            "past", "catchup" -> "g.start DESC"
            "all", "following" -> "CASE WHEN g.start<=?2 AND g.end>?2 THEN 0 ELSE ABS(g.start-?2) END,g.start"
            else -> "g.start"
        }
        // Keep the search and sort narrow, then fetch the full channel only for the 80 matches.
        return readableDatabase.rawQuery("""
            SELECT $decoratedColumns, hit.title, hit.start, hit.end, hit.description AS programmeDescription, hit.poster
            FROM (
                SELECT g.title,g.start,g.end,g.description,g.poster,i.id AS channelId
                FROM programmes g JOIN items i ON i.sourceId=g.sourceId AND i.epg=g.epg
                WHERE i.type='live' AND i.available=1 AND g.title LIKE ? ESCAPE '\' AND $where
                GROUP BY g.sourceId,g.epg,g.start ORDER BY $order LIMIT 80
            ) hit JOIN items i ON i.id=hit.channelId LEFT JOIN progress p ON p.itemId=i.id
            ORDER BY ${order.replace("g.", "hit.")}
        """.trimIndent(), arrayOf(escaped, now.toString())).use { cursor -> buildList { while (cursor.moveToNext()) {
            val channel = cursor.item()
            val programme = Programme(channel.sourceId, channel.epg, cursor.string("title"), cursor.long("start"), cursor.long("end"), cursor.string("programmeDescription"), cursor.string("poster"))
            add(programme to channel)
        } } }
    }
}
