package com.nuvio.app.features.player

import com.nuvio.app.features.streams.StreamBehaviorHints
import com.nuvio.app.features.streams.StreamItem
import com.nuvio.app.features.streams.StreamProxyHeaders

data class PersistedPlayerTrackPreference(
    val subtitleType: String? = null,
    val subtitleLanguage: String? = null,
    val subtitleName: String? = null,
    val subtitleTrackId: String? = null,
    val addonSubtitleId: String? = null,
    val addonSubtitleUrl: String? = null,
    val addonSubtitleItemId: String? = null,
    val addonSubtitleAddonName: String? = null,
    val audioLanguage: String? = null,
    val audioName: String? = null,
    val audioTrackId: String? = null,
    val subtitleIsForced: Boolean? = null,
)

/**
 * A dub source auto dub already found, checked and synced for one title or episode. The next open
 * loads it directly without searching again.
 */
data class PersistedAutoDubSource(
    val url: String,
    val name: String? = null,
    val description: String? = null,
    val sourceName: String? = null,
    val addonName: String = "",
    val addonId: String = "",
    val addonLogo: String? = null,
    val streamType: String? = null,
    val filename: String? = null,
    val videoHash: String? = null,
    val videoSize: Long? = null,
    val delayMs: Int = 0,
    val requestHeaders: Map<String, String> = emptyMap(),
    val infoHash: String? = null,
    val fileIdx: Int? = null,
    val trackers: List<String> = emptyList(),
) {
    internal fun toStreamItem(): StreamItem = StreamItem(
        name = name,
        title = name,
        description = description,
        url = url.takeIf { it.isNotBlank() },
        infoHash = infoHash,
        fileIdx = fileIdx,
        sources = trackers,
        sourceName = sourceName,
        addonName = addonName,
        addonId = addonId,
        addonLogo = addonLogo,
        streamType = streamType,
        behaviorHints = StreamBehaviorHints(
            videoHash = videoHash,
            videoSize = videoSize,
            filename = filename,
            proxyHeaders = requestHeaders.takeIf { it.isNotEmpty() }?.let { StreamProxyHeaders(request = it) },
        ),
    )
}

internal fun StreamItem.toPersistedAutoDubSource(delayMs: Int = 0): PersistedAutoDubSource? {
    val directUrl = playableDirectUrl ?: url?.takeIf { it.isNotBlank() } ?: ""
    val torrentHash = p2pInfoHash
    if (directUrl.isBlank() && torrentHash.isNullOrBlank()) return null
    return PersistedAutoDubSource(
        url = directUrl,
        name = name,
        description = description,
        sourceName = sourceName,
        addonName = addonName,
        addonId = addonId,
        addonLogo = addonLogo,
        streamType = streamType,
        filename = behaviorHints.filename,
        videoHash = behaviorHints.videoHash,
        videoSize = behaviorHints.videoSize,
        delayMs = delayMs,
        requestHeaders = sanitizePlaybackHeaders(behaviorHints.proxyHeaders?.request),
        infoHash = torrentHash,
        fileIdx = p2pFileIdx,
        trackers = p2pTrackers,
    )
}

private const val AUTO_DUB_FIELD_SEP = "\u001F"
private const val AUTO_DUB_HEADER_SEP = "\u001E"
private const val AUTO_DUB_PAIR_SEP = "\u001D"
private const val AUTO_DUB_TRACKER_SEP = "\u001C"

internal fun PersistedAutoDubSource.encode(): String {
    val headers = requestHeaders.entries.joinToString(AUTO_DUB_HEADER_SEP) { (key, value) ->
        "$key$AUTO_DUB_PAIR_SEP$value"
    }
    val trackersEncoded = trackers.filter { it.isNotBlank() }.joinToString(AUTO_DUB_TRACKER_SEP)
    return listOf(
        url,
        name.orEmpty(),
        description.orEmpty(),
        sourceName.orEmpty(),
        addonName,
        addonId,
        addonLogo.orEmpty(),
        streamType.orEmpty(),
        filename.orEmpty(),
        videoHash.orEmpty(),
        videoSize?.toString().orEmpty(),
        delayMs.coerceIn(AUDIO_DELAY_MIN_MS, AUDIO_DELAY_MAX_MS).toString(),
        headers,
        infoHash.orEmpty(),
        fileIdx?.toString().orEmpty(),
        trackersEncoded,
    ).joinToString(AUTO_DUB_FIELD_SEP)
}

internal fun decodePersistedAutoDubSource(raw: String?): PersistedAutoDubSource? {
    if (raw.isNullOrBlank()) return null
    val parts = raw.split(AUTO_DUB_FIELD_SEP, limit = 16)
    if (parts.size < 12) return null
    val url = parts[0].trim()
    val infoHash = parts.getOrNull(13)?.trim()?.ifBlank { null }
    if (url.isBlank() && infoHash.isNullOrBlank()) return null
    val headers = parts.getOrNull(12).orEmpty()
        .split(AUTO_DUB_HEADER_SEP)
        .mapNotNull { entry ->
            val separator = entry.indexOf(AUTO_DUB_PAIR_SEP)
            if (separator <= 0) return@mapNotNull null
            val key = entry.substring(0, separator).trim()
            val value = entry.substring(separator + 1).trim()
            if (key.isBlank() || value.isBlank()) null else key to value
        }
        .toMap()
    val trackers = parts.getOrNull(15).orEmpty()
        .split(AUTO_DUB_TRACKER_SEP)
        .map { it.trim() }
        .filter { it.isNotBlank() }
    return PersistedAutoDubSource(
        url = url,
        name = parts[1].ifBlank { null },
        description = parts[2].ifBlank { null },
        sourceName = parts[3].ifBlank { null },
        addonName = parts[4],
        addonId = parts[5],
        addonLogo = parts[6].ifBlank { null },
        streamType = parts[7].ifBlank { null },
        filename = parts[8].ifBlank { null },
        videoHash = parts[9].ifBlank { null },
        videoSize = parts[10].toLongOrNull(),
        delayMs = parts[11].toIntOrNull()?.coerceIn(AUDIO_DELAY_MIN_MS, AUDIO_DELAY_MAX_MS) ?: 0,
        requestHeaders = headers,
        infoHash = infoHash,
        fileIdx = parts.getOrNull(14)?.trim()?.toIntOrNull(),
        trackers = trackers,
    )
}

object PersistedSubtitleSelectionType {
    const val INTERNAL = "INTERNAL"
    const val ADDON = "ADDON"
    const val DISABLED = "DISABLED"
}

internal expect object PlayerTrackPreferenceStorage {
    fun load(contentId: String): PersistedPlayerTrackPreference?
    fun save(contentId: String, preference: PersistedPlayerTrackPreference)
    fun loadSubtitleDelayMs(videoId: String): Int?
    fun saveSubtitleDelayMs(videoId: String, delayMs: Int)
    fun loadAudioDelayMs(audioOutputKey: String): Int?
    fun saveAudioDelayMs(audioOutputKey: String, delayMs: Int)
    /** Recent "language|addon name" entries of addons that supplied a dub in that language. */
    fun loadPreferredDubAddons(): List<String>
    fun savePreferredDubAddons(entries: List<String>)
    /** The auto dub source already found for a title or episode; null clears it. */
    fun loadAutoDubSource(key: String): PersistedAutoDubSource?
    fun saveAutoDubSource(key: String, source: PersistedAutoDubSource?)
}
