package com.nuvio.app.features.player

import com.nuvio.app.core.ui.NuvioToastController
import com.nuvio.app.features.debrid.DirectDebridPlayableResult
import com.nuvio.app.features.debrid.DirectDebridPlaybackResolver
import com.nuvio.app.features.debrid.toastMessage
import com.nuvio.app.features.streams.StreamItem
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import nuvio.composeapp.generated.resources.Res
import nuvio.composeapp.generated.resources.player_audio_source_unavailable
import org.jetbrains.compose.resources.getString

/** Whether a stream can be the audio source of the video playing now. */
internal fun StreamItem.canBePlayerAudioSource(): Boolean =
    playableDirectUrl != null || DirectDebridPlaybackResolver.shouldResolveToPlayableStream(this)

internal fun PlayerScreenRuntime.isActiveAudioSourceStream(stream: StreamItem): Boolean {
    val active = activeAudioSourceStream ?: return false
    val activeKey = active.playerSourceIdentityKey()
    val streamKey = stream.playerSourceIdentityKey()
    return if (activeKey != null && streamKey != null) activeKey == streamKey else active === stream
}

/**
 * Picks [stream] as the audio source for the video playing now; null goes back to the audio
 * tracks of the video source itself. The video and the playback position stay the same.
 */
internal fun PlayerScreenRuntime.selectPlayerAudioSource(stream: StreamItem?) {
    if (stream == null) {
        applyPlayerAudioSource(stream = null, url = null)
        return
    }
    val directUrl = stream.playableDirectUrl
    if (directUrl != null) {
        applyPlayerAudioSource(stream, directUrl)
        return
    }
    if (DirectDebridPlaybackResolver.shouldResolveToPlayableStream(stream)) {
        scope.launch {
            val resolved = try {
                DirectDebridPlaybackResolver.resolveToPlayableStream(
                    stream = stream,
                    season = activeSeasonNumber,
                    episode = activeEpisodeNumber,
                )
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                DirectDebridPlayableResult.Error
            }
            when (resolved) {
                is DirectDebridPlayableResult.Success -> {
                    val url = resolved.stream.playableDirectUrl
                    if (url != null) {
                        applyPlayerAudioSource(stream, url)
                    } else {
                        NuvioToastController.show(getString(Res.string.player_audio_source_unavailable))
                    }
                }
                else -> NuvioToastController.show(
                    resolved.toastMessage() ?: getString(Res.string.player_audio_source_unavailable),
                )
            }
        }
        return
    }
    scope.launch {
        NuvioToastController.show(getString(Res.string.player_audio_source_unavailable))
    }
}

internal fun PlayerScreenRuntime.clearPlayerAudioSource() {
    resetAutoSyncedAudioDelay()
    activeSourceAudioUrl = null
    activeAudioSourceStream = null
    activeAudioSourceHeaders = emptyMap()
    audioSourceAutoSelectPending = false
}

private fun PlayerScreenRuntime.applyPlayerAudioSource(stream: StreamItem?, url: String?) {
    val normalizedUrl = url?.trim()?.takeIf { it.isNotBlank() && it != activeSourceUrl }
    if (stream != null && normalizedUrl == activeSourceAudioUrl) return
    if (normalizedUrl == null && activeSourceAudioUrl == null && activeAudioSourceStream == null) return
    val currentPositionMs = playbackSnapshot.positionMs.coerceAtLeast(0L)
    resetAutoSyncedAudioDelay()
    activeAudioSourceStream = if (normalizedUrl != null) stream else null
    activeAudioSourceHeaders = if (normalizedUrl != null) {
        sanitizePlaybackHeaders(stream?.behaviorHints?.proxyHeaders?.request)
    } else {
        emptyMap()
    }
    audioSourceAutoSelectPending = normalizedUrl != null
    activeSourceAudioUrl = normalizedUrl
    // The player restarts to join the video and the audio source; keep the current position.
    activeInitialPositionMs = currentPositionMs
    activeInitialProgressFraction = null
}
