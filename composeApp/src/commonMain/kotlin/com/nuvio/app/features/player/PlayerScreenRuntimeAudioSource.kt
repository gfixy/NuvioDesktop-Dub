package com.nuvio.app.features.player

import com.nuvio.app.core.ui.NuvioToastController
import com.nuvio.app.isDesktop
import com.nuvio.app.features.debrid.DirectDebridPlayableResult
import com.nuvio.app.features.debrid.DirectDebridPlaybackResolver
import com.nuvio.app.features.debrid.toastMessage
import com.nuvio.app.features.p2p.P2pSettingsRepository
import com.nuvio.app.features.servers.ServerPlayback
import com.nuvio.app.features.servers.serverPlaybackMessage
import com.nuvio.app.features.streams.StreamItem
import com.nuvio.app.features.usenet.UsenetPlayback
import com.nuvio.app.features.usenet.UsenetRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import nuvio.composeapp.generated.resources.Res
import nuvio.composeapp.generated.resources.player_audio_source_auto_selected
import nuvio.composeapp.generated.resources.player_audio_source_unavailable
import org.jetbrains.compose.resources.getString

/** Whether a stream can be the audio source of the video playing now. */
internal fun StreamItem.canBePlayerAudioSource(): Boolean =
    playableDirectUrl != null ||
        DirectDebridPlaybackResolver.shouldResolveToPlayableStream(this) ||
        needsServerPreparation ||
        (needsUsenetPreparation && UsenetRepository.isSupported) ||
        canStreamAsP2pAudio()

/** True when the stream is a torrent that the P2P engine can open while P2P is on. */
internal fun StreamItem.canStreamAsP2pAudio(): Boolean =
    needsLocalDebridResolve &&
        p2pInfoHash != null &&
        P2pSettingsRepository.isVisible &&
        P2pSettingsRepository.uiState.value.p2pEnabled

internal fun PlayerScreenRuntime.isActiveAudioSourceStream(stream: StreamItem): Boolean {
    val active = activeAudioSourceStream ?: return false
    val activeKey = active.playerSourceIdentityKey()
    val streamKey = stream.playerSourceIdentityKey()
    return if (activeKey != null && streamKey != null) activeKey == streamKey else active === stream
}

private suspend fun showAudioSourceUnavailable() {
    NuvioToastController.show(getString(Res.string.player_audio_source_unavailable))
}

/**
 * Picks [stream] as the audio source for the video playing now; null goes back to the audio
 * tracks of the video source itself. The playback position is kept.
 * Direct links load at once; torrents, server links, Usenet releases and debrid links are
 * prepared first. [notifyOnApplied] tells the found-and-loaded message when it is ready.
 * [userInitiated] stops auto dub for this playback so a manual pick is never overridden.
 */
internal fun PlayerScreenRuntime.selectPlayerAudioSource(
    stream: StreamItem?,
    notifyOnApplied: Boolean = false,
    userInitiated: Boolean = false,
) {
    if (userInitiated) onManualAudioSourceSelected()
    if (stream == null) {
        applyPlayerAudioSource(stream = null, url = null)
        return
    }
    // When this stream is already playing as the main video, reuse its active playback source
    // instead of starting a second session (which would conflict with P2P/torrent playback).
    val currentMain = activeStream
    if (currentMain != null) {
        val currentKey = currentMain.playerSourceIdentityKey()
        val streamKey = stream.playerSourceIdentityKey()
        val sameAsMain = if (currentKey != null && streamKey != null) currentKey == streamKey else currentMain === stream
        if (sameAsMain) {
            // The stream playing as the main video brings its own audio; never attach its URL as
            // a second external audio file (that re-reads the same stream and freezes the player).
            applyPlayerAudioSource(stream = null, url = null)
            return
        }
    }
    val directUrl = stream.playableDirectUrl
    if (directUrl != null) {
        resetAudioSourceP2pSelection()
        finishAudioSourceSelection(stream, directUrl, notifyOnApplied)
        return
    }
    if (DirectDebridPlaybackResolver.shouldResolveToPlayableStream(stream)) {
        resetAudioSourceP2pSelection()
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
                        finishAudioSourceSelection(stream, url, notifyOnApplied)
                    } else {
                        showAudioSourceUnavailable()
                    }
                }
                else -> NuvioToastController.show(
                    resolved.toastMessage() ?: getString(Res.string.player_audio_source_unavailable),
                )
            }
        }
        return
    }
    if (stream.needsServerPreparation) {
        resetAudioSourceP2pSelection()
        scope.launch {
            runCatching { ServerPlayback.prepare(stream) }
                .onFailure { if (it is CancellationException) throw it }
                .onSuccess { prepared ->
                    val url = prepared.playableDirectUrl
                    if (url != null) {
                        finishAudioSourceSelection(stream, url, notifyOnApplied)
                    } else {
                        showAudioSourceUnavailable()
                    }
                }
                .onFailure { NuvioToastController.show(it.serverPlaybackMessage()) }
        }
        return
    }
    if (stream.needsUsenetPreparation && UsenetRepository.isSupported) {
        resetAudioSourceP2pSelection()
        scope.launch {
            val prepared = try {
                UsenetPlayback.prepare(stream, activeSeasonNumber, activeEpisodeNumber)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                NuvioToastController.show(UsenetPlayback.failureMessage(error))
                return@launch
            }
            val url = prepared.playableDirectUrl
            if (url != null) {
                finishAudioSourceSelection(stream, url, notifyOnApplied)
            } else {
                showAudioSourceUnavailable()
            }
        }
        return
    }
    if (stream.canStreamAsP2pAudio()) {
        if (activeTorrentInfoHash != null) {
            scope.launch { showAudioSourceUnavailable() }
            return
        }
        clearPlayerAudioSource()
        audioSourceP2pStream = stream
        audioSourceP2pInfoHash = stream.p2pInfoHash
        audioSourceP2pFileIdx = stream.p2pFileIdx
        audioSourceP2pFilename = stream.behaviorHints.filename
        audioSourceP2pTrackers = stream.p2pTrackers
        audioSourceNotifyOnApplied = notifyOnApplied
        return
    }
    scope.launch { showAudioSourceUnavailable() }
}

/** Loads [url] as the audio source of [stream] and shows the found message when asked. */
internal fun PlayerScreenRuntime.finishAudioSourceSelection(
    stream: StreamItem,
    url: String,
    notifyOnApplied: Boolean,
) {
    applyPlayerAudioSource(stream, url)
    audioSourceNotifyOnApplied = false
    if (notifyOnApplied) {
        scope.launch {
            NuvioToastController.show(
                getString(Res.string.player_audio_source_auto_selected, stream.streamLabel),
            )
        }
    }
}

internal fun PlayerScreenRuntime.clearPlayerAudioSource() {
    resetAutoSyncedAudioDelay()
    releaseAudioSourceUrl(activeSourceAudioUrl)
    activeSourceAudioUrl = null
    activeAudioSourceStream = null
    autoDubVerifiedLanguageCode = null
    activeAudioSourceHeaders = emptyMap()
    audioSourceAutoSelectPending = false
    resetAudioSourceP2pSelection()
}

/** Ends the engine session behind an audio-only URL; the video's own URL is left alone. */
private fun PlayerScreenRuntime.releaseAudioSourceUrl(url: String?) {
    if (url == null || url == activeSourceUrl) return
    UsenetPlayback.release(url)
    ServerPlayback.stop(url)
}

private fun PlayerScreenRuntime.resetAudioSourceP2pSelection() {
    if (
        audioSourceP2pStream == null &&
        audioSourceP2pInfoHash == null &&
        audioSourceNotifyOnApplied.not()
    ) return
    audioSourceP2pStream = null
    audioSourceP2pInfoHash = null
    audioSourceP2pFileIdx = null
    audioSourceP2pFilename = null
    audioSourceP2pTrackers = emptyList()
    audioSourceNotifyOnApplied = false
}

private fun PlayerScreenRuntime.applyPlayerAudioSource(stream: StreamItem?, url: String?) {
    val normalizedUrl = url?.trim()?.takeIf { it.isNotBlank() && it != activeSourceUrl }
    if (stream != null && normalizedUrl == activeSourceAudioUrl) return
    if (normalizedUrl == null && activeSourceAudioUrl == null && activeAudioSourceStream == null) return
    val currentPositionMs = playbackSnapshot.positionMs.coerceAtLeast(0L)
    resetAutoSyncedAudioDelay()
    if (normalizedUrl != activeSourceAudioUrl) releaseAudioSourceUrl(activeSourceAudioUrl)
    activeAudioSourceStream = if (normalizedUrl != null) stream else null
    activeAudioSourceHeaders = if (normalizedUrl != null) {
        sanitizePlaybackHeaders(stream?.behaviorHints?.proxyHeaders?.request)
    } else {
        emptyMap()
    }
    // Desktop attaches the external audio live to the running player, so changing the position
    // keys there would reattach and reload the player (the source waits). Other platforms rebuild
    // playback on audio-source changes and need the current position to resume from.
    if (!isDesktop) {
        activeInitialPositionMs = currentPositionMs
        activeInitialProgressFraction = null
    }
    audioSourceAutoSelectPending = normalizedUrl != null
    activeSourceAudioUrl = normalizedUrl
}
