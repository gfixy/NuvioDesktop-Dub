package com.nuvio.app.features.player

import com.nuvio.app.core.ui.NuvioToastController
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import nuvio.composeapp.generated.resources.Res
import nuvio.composeapp.generated.resources.player_audio_source_auto_synced
import org.jetbrains.compose.resources.getString

/**
 * After a picked audio source is playing, compares it with the video's own audio and applies the
 * delay that lines them up. Runs in the background; does nothing when the setting is off or when
 * the platform cannot decode the audio for analysis.
 */
internal fun PlayerScreenRuntime.startAudioSourceAutoSyncIfNeeded(externalTrackLanguage: String? = null) {
    val audioUrl = activeSourceAudioUrl?.takeIf { it.isNotBlank() && it != activeSourceUrl } ?: return
    if (!playerSettingsUiState.audioSourceAutoSyncEnabled) return
    val analyzer = createAudioSourceSyncAnalyzer() ?: return
    val isP2p = activeTorrentInfoHash != null
    val referenceUrl = if (isP2p) p2pResolvedSourceUrl ?: return else activeSourceUrl
    val referenceHeaders = if (isP2p) emptyMap() else activeSourceHeaders
    val targetHeaders = activeAudioSourceHeaders
    fun usableLanguage(raw: String?): String? =
        raw?.trim()?.takeIf { it.isNotBlank() && !it.equals("und", ignoreCase = true) && !it.equals("unknown", ignoreCase = true) }
    // Sample the track that actually plays: another track of a multi-audio release would
    // line up with the wrong sound and give a false offset.
    val referenceLanguage = usableLanguage(
        audioTracks.firstOrNull { it.isSelected && !it.isExternal }?.language
            ?: audioTracks.firstOrNull { !it.isExternal }?.language,
    )
    val targetLanguage = usableLanguage(externalTrackLanguage)
        ?: usableLanguage(audioTracks.firstOrNull { it.isSelected && it.isExternal }?.language)
        ?: usableLanguage(activeAudioSourceLanguageCode())

    audioAutoSyncJob?.cancel()
    audioAutoSyncJob = scope.launch {
        var durationMs = playbackSnapshot.durationMs
        var waitedMs = 0L
        while (durationMs <= 0L && waitedMs < 20_000L) {
            if (activeSourceAudioUrl != audioUrl) return@launch
            delay(500L)
            waitedMs += 500L
            durationMs = playbackSnapshot.durationMs
        }
        if (activeSourceAudioUrl != audioUrl || !playerSettingsUiState.audioSourceAutoSyncEnabled) {
            return@launch
        }
        val delayMs = try {
            analyzer.analyzeDelayMs(
                referenceUrl = referenceUrl,
                referenceHeaders = referenceHeaders,
                targetUrl = audioUrl,
                targetHeaders = targetHeaders,
                durationMs = durationMs,
                referenceLanguage = referenceLanguage,
                targetLanguage = targetLanguage,
            )
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            null
        } ?: return@launch
        if (activeSourceAudioUrl != audioUrl || !playerSettingsUiState.audioSourceAutoSyncEnabled) {
            return@launch
        }
        applyAutoSyncedAudioDelay(delayMs)
        NuvioToastController.show(getString(Res.string.player_audio_source_auto_synced, delayMs))
    }
}
