package app.tellyho.player

import org.json.JSONArray
import org.json.JSONObject

object FavouriteBackup {
    fun export(store: LibraryStore): String {
        val sources = store.sources().associateBy { it.id }
        val channels = JSONArray()
        store.favourites().forEach { favourite -> channels.put(JSONObject()
            .put("provider", sources[favourite.sourceId]?.name.orEmpty()).put("name", favourite.name).put("epg", favourite.epg)
            .put("key", favourite.preferredKey).put("quality", favourite.quality).put("catchup", favourite.catchup)) }
        return JSONObject().put("format", "livingroom-iptv-favourites").put("version", 1).put("channels", channels).toString(2)
    }
    fun restore(store: LibraryStore, text: String): Int {
        require(text.length <= 2_000_000) { "This favourite list is too large." }
        val data = JSONObject(text)
        require(data.optString("format") == "livingroom-iptv-favourites" && data.optInt("version") == 1) { "This is not a supported Telly Ho! favourite list." }
        val channels = data.getJSONArray("channels")
        require(channels.length() <= 10000) { "This favourite list is too large." }
        val sources = store.sources()
        require(sources.isNotEmpty()) { "Add your provider before restoring favourites." }
        val profiles = (0 until channels.length()).map { index ->
            val channel = channels.getJSONObject(index)
            val source = sources.singleOrNull { it.name == channel.optString("provider") } ?: sources.singleOrNull()
            require(source != null) { "Add providers with the same names as the saved list before restoring it." }
            val name = channel.getString("name")
            require(name.isNotBlank() && name.length <= 255) { "The favourite list contains an invalid channel." }
            Favourite(sourceId = source.id, name = name, epg = channel.optString("epg").take(255), preferredKey = channel.optString("key").take(100), quality = channel.optString("quality").takeIf { it in listOf("", "fhd", "hd", "uhd", "sd") }.orEmpty(), catchup = channel.optBoolean("catchup"), order = index)
        }
        return store.restoreFavourites(profiles)
    }
}
