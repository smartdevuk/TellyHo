package app.tellyho.player

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.Tracks
import androidx.media3.common.util.UnstableApi
import java.util.Locale

internal data class AudioTrackInfo(val group: Tracks.Group, val index: Int, val label: String,
                                   val supported: Boolean, val selected: Boolean)

private val audioFormatNames = mapOf(
    "audio/mp4a-latm" to "AAC", "audio/mpeg" to "MP3", "audio/mpeg-l1" to "MP1", "audio/mpeg-l2" to "MP2",
    "audio/ac3" to "Dolby Digital (AC-3)", "audio/eac3" to "Dolby Digital Plus (E-AC-3)",
    "audio/eac3-joc" to "Dolby Atmos (E-AC-3)", "audio/ac4" to "AC-4", "audio/vnd.dts" to "DTS",
    "audio/vnd.dts.hd" to "DTS-HD", "audio/vnd.dts.uhd" to "DTS:X", "audio/true-hd" to "TrueHD",
    "audio/flac" to "FLAC", "audio/opus" to "Opus", "audio/vorbis" to "Vorbis", "audio/raw" to "PCM",
    "audio/alac" to "ALAC", "audio/g711-alaw" to "G.711 A-law", "audio/g711-mlaw" to "G.711 µ-law",
    "audio/3gpp" to "AMR", "audio/amr-wb" to "AMR-WB"
)

private fun audioMime(format: Format): String? = format.sampleMimeType?.lowercase(Locale.ROOT)?.takeIf(audioFormatNames::containsKey)

@OptIn(UnstableApi::class)
internal fun audioTracks(tracks: Tracks): List<AudioTrackInfo> = tracks.groups.filter { it.type == C.TRACK_TYPE_AUDIO }.flatMap { group ->
    (0 until group.length).map { index ->
        val format = group.getTrackFormat(index)
        val language = format.language?.takeIf { it != "und" && it.matches(Regex("[A-Za-z]{2,3}(?:-[A-Za-z0-9]{2,8}){0,3}")) }
            ?.let { Locale.forLanguageTag(it).displayLanguage }?.takeIf(String::isNotBlank)
        val label = listOfNotNull(language, audioMime(format)?.let(audioFormatNames::get) ?: "Unknown audio format",
            format.channelCount.takeIf { it > 0 }?.let { "$it ${if (it == 1) "channel" else "channels"}" }).joinToString(" · ")
        AudioTrackInfo(group, index, label, group.isTrackSupported(index), group.isTrackSelected(index))
    }
}

internal fun audioTrackNotice(tracks: Tracks): String {
    val audio = audioTracks(tracks)
    return when {
        tracks.isEmpty -> "Audio tracks have not loaded yet."
        audio.isEmpty() -> "This stream has no audio tracks."
        audio.any { it.selected } -> ""
        audio.none { it.supported } -> "This device cannot play this stream’s audio format. Try another version of the channel."
        else -> "No audio track is selected. Choose Automatic or an available track."
    }
}

@OptIn(UnstableApi::class)
internal fun audioTrackSummary(tracks: Tracks): String {
    val audio = audioTracks(tracks)
    if (audio.isEmpty()) return if (tracks.isEmpty) "Audio tracks · Not loaded" else "Audio tracks · None"
    // Only known MIME types and numeric properties are copied into shareable diagnostics.
    return audio.mapIndexed { number, track ->
        val format = track.group.getTrackFormat(track.index)
        listOfNotNull("Audio ${number + 1}", audioMime(format) ?: "Unknown format",
            format.channelCount.takeIf { it > 0 }?.let { "$it channels" },
            format.sampleRate.takeIf { it > 0 }?.let { "$it Hz" },
            if (track.supported) "Supported" else "Unsupported",
            if (track.selected) "Selected" else "Not selected").joinToString(" · ")
    }.joinToString("\n")
}
