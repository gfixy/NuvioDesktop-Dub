package com.nuvio.app.features.player

import com.nuvio.app.features.streams.StreamItem
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

private const val NextEpisodeDubPrefetchLimit = 24
private const val NextEpisodeDubPrefetchPollMs = 500L
private const val NextEpisodeDubPrefetchTimeoutMs = 60_000L

private val NextEpisodeDubStreams = mutableMapOf<String, List<StreamItem>>()
private val NextEpisodeDubStreamsLock = SynchronizedObject()

internal fun nextEpisodeDubPrefetchKey(
    targetLanguage: String?,
    requestType: String,
    videoId: String,
    seasonNumber: Int?,
    episodeNumber: Int?,
): String? {
    val language = normalizeLanguageCode(targetLanguage)?.takeUnless { languageCode ->
        languageCode.isBlank() ||
            languageCode == "und" ||
            languageCode == "unknown" ||
            languageCode == AudioLanguageOption.DEFAULT ||
            languageCode == AudioLanguageOption.DEVICE ||
            languageCode == AudioLanguageOption.ORIGINAL
    } ?: return null
    if (requestType.isBlank() || videoId.isBlank()) return null
    return listOf(
        language,
        requestType,
        videoId,
        seasonNumber?.toString().orEmpty(),
        episodeNumber?.toString().orEmpty(),
    ).joinToString("|")
}

internal fun rememberNextEpisodeDubStreams(key: String, streams: List<StreamItem>) {
    val distinct = streams.distinctBy { stream -> stream.playerSourceIdentityKey() ?: stream.streamLabel }
    synchronized(NextEpisodeDubStreamsLock) {
        if (!NextEpisodeDubStreams.containsKey(key) && NextEpisodeDubStreams.size >= NextEpisodeDubPrefetchLimit) {
            NextEpisodeDubStreams.remove(NextEpisodeDubStreams.keys.firstOrNull() ?: return)
        }
        NextEpisodeDubStreams[key] = distinct
    }
}

internal fun nextEpisodeDubStreams(key: String?): List<StreamItem> {
    if (key == null) return emptyList()
    return synchronized(NextEpisodeDubStreamsLock) {
        NextEpisodeDubStreams[key].orEmpty()
    }
}

internal fun hasNextEpisodeDubPrefetch(key: String?): Boolean {
    if (key == null) return false
    return synchronized(NextEpisodeDubStreamsLock) { NextEpisodeDubStreams.containsKey(key) }
}

internal fun clearNextEpisodeDubStreams() {
    synchronized(NextEpisodeDubStreamsLock) {
        NextEpisodeDubStreams.clear()
    }
}

/**
 * Starts loading the next episode's streams while the current episode is still playing, so the
 * dub of the next episode is found before the viewer reaches it. The results are kept in memory
 * for [autoDubReadyStreams] to merge into the next episode's search. Runs only for series with
 * auto dub turned on and only once per episode and language.
 */
internal fun PlayerScreenRuntime.prefetchNextEpisodeDubIfNeeded() {
    val targetLanguage = normalizeLanguageCode(playerSettingsUiState.autoDubLanguage) ?: return
    val nextEpisode = nextEpisodeInfo?.takeIf { it.hasAired == true } ?: return
    val requestType = contentType ?: parentMetaType
    if (isNetworkOffline()) return
    val key = nextEpisodeDubPrefetchKey(
        targetLanguage = targetLanguage,
        requestType = requestType,
        videoId = nextEpisode.videoId,
        seasonNumber = nextEpisode.season,
        episodeNumber = nextEpisode.episode,
    ) ?: return
    if (nextEpisodeDubPrefetchKey == key || hasNextEpisodeDubPrefetch(key)) return

    nextEpisodeDubPrefetchJob?.cancel()
    nextEpisodeDubPrefetchKey = key
    val videoId = nextEpisode.videoId
    val season = nextEpisode.season
    val episode = nextEpisode.episode
    val parentId = parentMetaId
    nextEpisodeDubPrefetchJob = scope.launch {
        try {
            PlayerStreamsRepository.loadEpisodeStreams(
                type = requestType,
                parentMetaId = parentId,
                videoId = videoId,
                season = season,
                episode = episode,
            )
            var waitedMs = 0L
            while (waitedMs <= NextEpisodeDubPrefetchTimeoutMs) {
                if (!PlayerStreamsRepository.episodeStreamsRequestMatches(requestType, videoId, season, episode)) {
                    // Another panel or episode took over the shared episode search.
                    break
                }
                val state = PlayerStreamsRepository.episodeStreamsState.value
                val streams = state.groups.flatMap { group -> group.streams }
                if (streams.isNotEmpty() || !state.isAnyLoading) {
                    rememberNextEpisodeDubStreams(key, streams)
                }
                if (!state.isAnyLoading) break
                delay(NextEpisodeDubPrefetchPollMs)
                waitedMs += NextEpisodeDubPrefetchPollMs
            }
        } finally {
            if (nextEpisodeDubPrefetchKey == key) {
                nextEpisodeDubPrefetchJob = null
            }
        }
    }
}

internal fun PlayerScreenRuntime.cancelNextEpisodeDubPrefetch() {
    nextEpisodeDubPrefetchJob?.cancel()
    nextEpisodeDubPrefetchJob = null
    nextEpisodeDubPrefetchKey = null
}
