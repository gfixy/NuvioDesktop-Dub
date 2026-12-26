package com.nuvio.app.features.player

import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import com.nuvio.app.isDesktop
import com.nuvio.app.isIos
import nuvio.composeapp.generated.resources.Res
import nuvio.composeapp.generated.resources.compose_player_track_number
import org.jetbrains.compose.resources.stringResource
import kotlin.math.pow
import kotlin.math.roundToInt

data class AudioTrack(
    val index: Int,
    val id: String,
    val label: String,
    val language: String? = null,
    val isSelected: Boolean = false,
    val isExternal: Boolean = false,
    /** Codec name for the details line, such as "E-AC-3 JOC" or "AAC". */
    val codec: String? = null,
    /** Channel layout for the details line, such as "5.1" or "Stereo". */
    val channelLayout: String? = null,
    val channelCount: Int? = null,
    val sampleRateHz: Int? = null,
)

/** Words that mark an audio track as commentary or audio description, as the fork names them. */
private val AudioCommentaryHints = listOf("commentary", "comment", "coment", "komment", "yorum")
private val AudioDescriptionHints = listOf(
    "descriptive", "description", "audio description", "narration", "narrator", "sesli betimleme",
)

/** True when the track is a commentary or an audio description, which must never be the dub pick. */
internal fun AudioTrack.isCommentaryAudio(): Boolean {
    val text = label.lowercase()
    return AudioCommentaryHints.any { text.contains(it) } || AudioDescriptionHints.any { text.contains(it) }
}

/**
 * Lossless tier of a track: 4 TrueHD, 3 DTS-HD MA, 2 FLAC/ALAC, 1 PCM, or null when the codec or
 * name does not prove lossless. Mirrors the fork's LosslessAudioTrackDefault.
 */
internal fun AudioTrack.losslessTier(): Int? {
    val code = codec?.trim()?.lowercase().orEmpty()
    val name = label.trim().lowercase()

    if (code == "truehd" || code == "mlp" || code.contains("truehd") || "truehd" in name || "true hd" in name) return 4

    val nameSaysMa = "dts-hd ma" in name || "dts hd ma" in name || "dtshd ma" in name ||
        "master audio" in name || Regex("\\bma\\b").containsMatchIn(name)
    if (code == "dts-hd" || code.contains("dts-hd")) return 3
    if (code == "dts" && nameSaysMa) return 3
    if (code.isEmpty() && nameSaysMa && "dts" in name) return 3

    if (code == "flac" || code == "alac" || "flac" in name) return 2

    if (code == "pcm" || code == "wav" || code.startsWith("pcm_") || "lpcm" in name) return 1

    return null
}

/** Turns a codec tag, mime type or decoder name into the short name shown in the audio list. */
internal fun audioCodecDisplayName(raw: String?): String? {
    val value = raw?.trim()?.lowercase()?.takeIf { it.isNotBlank() } ?: return null
    return when {
        value.contains("eac3") || value.contains("e-ac-3") || value.contains("ec-3") ->
            if (value.contains("joc") || value.contains("atmos")) "E-AC-3 JOC" else "E-AC-3"
        value.contains("truehd") || value.contains("true hd") -> "TrueHD"
        value.contains("ac3") || value.contains("ac-3") -> "AC-3"
        value.contains("dts-hd") || value.contains("dtshd") || value.contains("dts hd") -> "DTS-HD"
        value.contains("dts") || value == "dca" -> "DTS"
        value.contains("aac") || value.contains("mp4a") -> "AAC"
        value.contains("mp3") || value.contains("mpeg audio") -> "MP3"
        value.contains("mp2") -> "MP2"
        value.contains("opus") -> "Opus"
        value.contains("vorbis") -> "Vorbis"
        value.contains("flac") -> "FLAC"
        value.contains("alac") -> "ALAC"
        value.contains("pcm") || value.contains("wav") -> "WAV"
        else -> raw.trim()
    }
}

internal fun audioChannelLayoutName(layout: String?, channelCount: Int?): String? {
    val normalized = layout?.trim()?.takeIf { it.isNotBlank() && !it.startsWith("unknown", ignoreCase = true) }
    if (normalized != null) {
        return when (normalized.lowercase()) {
            "mono" -> "Mono"
            "stereo" -> "Stereo"
            else -> normalized
        }
    }
    return when (channelCount) {
        1 -> "Mono"
        2 -> "Stereo"
        6 -> "5.1"
        8 -> "7.1"
        else -> channelCount?.takeIf { it > 0 }?.let { "${it}ch" }
    }
}

internal fun audioSampleRateLabel(sampleRateHz: Int?): String? {
    val hz = sampleRateHz?.takeIf { it > 0 } ?: return null
    val khzTenths = (hz + 50) / 100
    val whole = khzTenths / 10
    val fraction = khzTenths % 10
    return if (fraction == 0) "$whole kHz" else "$whole.$fraction kHz"
}

/** Format details shown under the language, such as "E-AC-3 JOC | 6 ch | 48 kHz". */
internal fun audioTrackDetailsLine(track: AudioTrack): String? {
    val parts = buildList {
        track.codec?.takeIf { it.isNotBlank() }?.let(::add)
        track.channelCount?.takeIf { it > 0 }?.let { add("$it ch") }
        audioSampleRateLabel(track.sampleRateHz)?.let(::add)
    }
    return parts.takeIf { it.isNotEmpty() }?.joinToString(" | ")
}

/** The codec and layout suffix of a track heading, such as "E-AC-3 JOC 5.1". */
internal fun audioTrackFormatSummary(track: AudioTrack): String? =
    listOfNotNull(
        track.codec?.takeIf { it.isNotBlank() },
        audioChannelLayoutName(track.channelLayout, track.channelCount),
    ).takeIf { it.isNotEmpty() }?.joinToString(" ")

data class SubtitleTrack(
    val index: Int,
    val id: String,
    val label: String,
    val language: String? = null,
    val isSelected: Boolean = false,
    val isForced: Boolean = false,
    val formatBadge: SubtitleFormatBadge? = null,
)

enum class SubtitleFormatBadge(val label: String) {
    ASS("ASS"),
    PGS("PGS"),
    VOBSUB("VobSub"),
    DVB("DVB"),
}

internal fun subtitleFormatBadgeForCodec(codec: String?): SubtitleFormatBadge? =
    when (codec?.trim()?.lowercase()) {
        "ass", "ssa" -> SubtitleFormatBadge.ASS
        "hdmv_pgs_subtitle", "pgssub" -> SubtitleFormatBadge.PGS
        "dvd_subtitle", "dvdsub" -> SubtitleFormatBadge.VOBSUB
        "dvb_subtitle", "dvbsub" -> SubtitleFormatBadge.DVB
        else -> null
    }

data class AddonSubtitle(
    val id: String,
    val url: String,
    val language: String,
    val display: String,
    val addonName: String? = null,
    val isSelected: Boolean = false,
    val label: String? = null,
    val title: String? = null,
)

internal enum class SubtitleTab {
    BuiltIn,
    Addons,
    Style,
}

const val SUBTITLE_DELAY_MIN_MS = -60_000
const val SUBTITLE_DELAY_MAX_MS = 60_000
const val SUBTITLE_DELAY_STEP_MS = 100
const val SUBTITLE_AUTO_SYNC_REACTION_COMPENSATION_MS = 300L
const val AUDIO_DELAY_MIN_MS = -60_000
const val AUDIO_DELAY_MAX_MS = 60_000
const val AUDIO_DELAY_STEP_MS = 25
const val AUDIO_AMPLIFICATION_MIN_DB = 0
const val AUDIO_AMPLIFICATION_MAX_DB = 10
/** Center channel level in the FFmpeg downmix, relative to the stream's own (or -3 dB). */
const val CENTER_MIX_LEVEL_MIN_DB = -10
const val CENTER_MIX_LEVEL_MAX_DB = 30

/** Speaker layouts the FFmpeg downmix can produce. */
enum class AudioOutputChannels(
    val settingValue: String,
    val channelCount: Int,
    val ffmpegLayoutName: String,
) {
    CHANNELS_2_0("2.0", 2, "stereo"),
    CHANNELS_2_1("2.1", 3, "2.1"),
    CHANNELS_3_0("3.0", 3, "3.0"),
    CHANNELS_3_1("3.1", 4, "3.1"),
    CHANNELS_4_0("4.0", 4, "4.0"),
    CHANNELS_4_1("4.1", 5, "4.1"),
    CHANNELS_5_0("5.0", 5, "5.0"),
    CHANNELS_5_1("5.1", 6, "5.1"),
    CHANNELS_7_0("7.0", 7, "7.0"),
    CHANNELS_7_1("7.1", 8, "7.1");

    companion object {
        /** Phones and tablets play stereo. */
        val default = CHANNELS_2_0

        fun fromSettingValue(value: String?): AudioOutputChannels =
            entries.firstOrNull { it.settingValue == value } ?: default
    }
}

/** Night mode level: how far dialogue and quiet sounds are lifted, from off to strong. */
enum class NightMode(val settingValue: String) {
    OFF("off"),
    LIGHT("light"),
    MEDIUM("medium"),
    STRONG("strong");

    companion object {
        fun fromSettingValue(value: String?): NightMode =
            entries.firstOrNull { it.settingValue == value } ?: OFF
    }
}

/** The downmix setting only works through the app's FFmpeg audio decoder ("Prefer app decoders"). */
val PlayerSettingsUiState.effectiveDownmixEnabled: Boolean
    get() = downmixEnabled && decoderPriority == 2

/** Linear gain factor for an amplification of [db] decibels. */
internal fun audioAmplificationGain(db: Int): Double =
    10.0.pow(db.coerceIn(AUDIO_AMPLIFICATION_MIN_DB, AUDIO_AMPLIFICATION_MAX_DB) / 20.0)

internal const val SUBTITLE_OUTLINE_WIDTH_DEFAULT = 2
internal val subtitleOutlineWidthRange: IntRange = 1..5

internal val subtitleFontSizeRangeSp: IntRange
    get() = if (isDesktop || isIos) 6..40 else 12..60

data class SubtitleStyleState(
    val textColor: Color = Color.White,
    val backgroundColor: Color = Color.Transparent,
    val outlineColor: Color = Color.Black,
    val outlineEnabled: Boolean = true,
    val outlineWidth: Int = SUBTITLE_OUTLINE_WIDTH_DEFAULT,
    val bold: Boolean = false,
    val fontSizeSp: Int = 18,
    val bottomOffset: Int = 20,
    val stripSdh: Boolean = false,
    val useForcedSubtitles: Boolean = true,
    val showOnlyPreferredLanguages: Boolean = false,
    val appearance: SubtitleAppearance = SubtitleAppearance(),
) {
    companion object {
        val DEFAULT = SubtitleStyleState()
    }
}

data class SubtitleSyncCue(
    val startTimeMs: Long,
    val endTimeMs: Long = startTimeMs + 5_000L,
    val text: String,
)

data class SubtitleAutoSyncUiState(
    val capturedPositionMs: Long? = null,
    val cues: List<SubtitleSyncCue> = emptyList(),
    val isLoading: Boolean = false,
    val errorMessage: String? = null,
)

val SubtitleColorSwatches = listOf(
    Color.White,
    Color(0xFFFFD700),
    Color(0xFF00E5FF),
    Color(0xFFFF5C5C),
    Color(0xFF00FF88),
    Color(0xFF9B59B6),
    Color(0xFFF97316),
    Color(0xFF22C55E),
    Color(0xFF3B82F6),
    Color.Black,
)

val SubtitleBackgroundColorSwatches = listOf(
    Color.Transparent,
    Color.Black.copy(alpha = 0.55f),
    Color(0xFF111827).copy(alpha = 0.72f),
    Color(0xFF7F1D1D).copy(alpha = 0.68f),
    Color(0xFF064E3B).copy(alpha = 0.68f),
    Color(0xFF1E3A8A).copy(alpha = 0.68f),
)

fun Color.toStorageHexString(): String {
    fun component(value: Float): String =
        (value * 255f).roundToInt().coerceIn(0, 255).toString(16).padStart(2, '0').uppercase()

    return buildString {
        append('#')
        append(component(alpha))
        append(component(red))
        append(component(green))
        append(component(blue))
    }
}

fun subtitleColorFromStorage(value: String?): Color? {
    val normalized = value
        ?.trim()
        ?.removePrefix("#")
        ?.takeIf { it.length == 6 || it.length == 8 }
        ?: return null

    val argb = if (normalized.length == 6) {
        "FF$normalized"
    } else {
        normalized
    }

    val parsed = argb.toLongOrNull(16) ?: return null
    return Color(
        red = ((parsed shr 16) and 0xFF).toFloat() / 255f,
        green = ((parsed shr 8) and 0xFF).toFloat() / 255f,
        blue = (parsed and 0xFF).toFloat() / 255f,
        alpha = ((parsed shr 24) and 0xFF).toFloat() / 255f,
    )
}

data class SubtitleAudioUiState(
    val audioTracks: List<AudioTrack> = emptyList(),
    val subtitleTracks: List<SubtitleTrack> = emptyList(),
    val addonSubtitles: List<AddonSubtitle> = emptyList(),
    val isLoadingAddonSubtitles: Boolean = false,
    val addonSubtitleError: String? = null,
    val selectedAudioIndex: Int = -1,
    val selectedSubtitleIndex: Int = -1,
    val selectedAddonSubtitleId: String? = null,
    val useCustomSubtitles: Boolean = false,
    val subtitleStyle: SubtitleStyleState = SubtitleStyleState.DEFAULT,
    val showAudioModal: Boolean = false,
    val showSubtitleModal: Boolean = false,
)

@Composable
fun localizedTrackDisplayName(label: String?, language: String?, index: Int): String {
    if (!label.isNullOrBlank()) return label
    if (!language.isNullOrBlank()) return languageLabelForCode(language)
    return stringResource(Res.string.compose_player_track_number, index + 1)
}
