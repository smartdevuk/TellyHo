package app.tellyho.player

import java.text.Normalizer
import java.util.Locale

// Live recovery is intentionally independent from the persisted favourite matcher.
// Even a shared guide ID is not enough to switch feeds (sports feeds commonly reuse it).
internal data class LiveStation(val name: String, val region: String, val shift: String) {
    companion object {
        private val separators = Regex("""[^\p{L}\p{N}+]+""")
        private val accents = Regex("""\p{M}+""")
        private val providerTags = Regex(
            """\b(?:united kingdom|uk|gb|gbr|full *hd|ultra *hd|[fu]?hd|sd|4k|hdr(?:10)?|(?:2160|1080|720|576|480)[ip]?(?:25|30|50|60)?|(?:24|25|30|50|60) *(?:fps|hz)|hevc|avc|[hx] *26[45]|hls|mpeg *ts|raw|backup(?: *\d+)?|vip)\b"""
        )
        private val attachedFormat = Regex("""(?<=[\p{L}\p{N}])(?:uhd|fhd|hd|sd|4k)(?=\b|\d{2}fps\b)""")
        private val numbers = Regex("""^(bbc|itv) *(one|two|three|four)\b""")
        private val numberCodes = mapOf("one" to "1", "two" to "2", "three" to "3", "four" to "4")
        private val shiftLabel = Regex("""(?:\+|plus)\s*(\d+)(?:\s*(?:hours?|hrs?|h))?""")
        private val regionalLabel = Regex(
            """\b(?:northern ireland|north west|north east|south west|south east|east midlands|west midlands|scotland|wales|london|yorkshire|midlands|anglia|meridian|granada|central|border|ulster|east|west)\b"""
        )
        private val capitals = Regex("""([a-z0-9])([A-Z])""")
        private val football = Regex("""^sky(?:sports?|spts?)?football$""")
        private val ukRegion = Regex("""(?:bbc(?:one|two|1|2)|itv1?)(scotland|wales|london|northernireland|ulster)""")

        fun from(label: String, epg: String): LiveStation {
            val title = Normalizer.normalize(label, Normalizer.Form.NFKD).lowercase(Locale.ROOT).replace(accents, "")
            val guide = epg.replace(capitals, "$1 $2").lowercase(Locale.ROOT).replace(separators, " ")
            val shift = shiftLabel.find(title) ?: shiftLabel.find(guide)
            val words = title.replace(shiftLabel, " ").replace(separators, " ")
                .replace(providerTags, " ").replace(attachedFormat, " ").trim()
            val region = regionalLabel.find(words)?.value ?: regionalLabel.find(guide)?.value
                ?: ukRegion.find(guide.replace(" ", ""))?.groupValues?.get(1)
            val name = numbers.replace(words) { it.groupValues[1] + numberCodes.getValue(it.groupValues[2]) }
                .replace(" ", "").replace(football, "skyfootball")
            return LiveStation(name, region.orEmpty().replace(" ", ""), shift?.groupValues?.get(1).orEmpty())
        }
    }

    // Narrow the SQLite scan cheaply before normalising names. Keep the common
    // letters even if e.g. BBC One and BBC1, or Sky Sports Football and Sky Football.
    val namePattern: String get() = name.takeWhile { it in 'a'..'z' }.take(3)
        .map { it.toString() }.joinToString("%", prefix = "%", postfix = "%")
}

internal fun sameStation(original: Channel, candidate: Channel): Boolean {
    if (original.type != "live" || candidate.type != "live" || !candidate.available || original.sourceId != candidate.sourceId) return false
    val target = LiveStation.from(original.name, original.epg)
    return target.name.isNotBlank() && target == LiveStation.from(candidate.name, candidate.epg)
}
