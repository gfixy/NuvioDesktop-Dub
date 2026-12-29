package com.nuvio.app.features.player

/** Result of comparing an external audio source with the video's own audio. */
internal sealed interface AudioSourceSyncOutcome {
    /** A reliable offset was found; 0 means the tracks already line up. */
    data class Matched(val delayMs: Int) : AudioSourceSyncOutcome

    /** The analysis could not get a reliable offset within the time limit. */
    data object Unreliable : AudioSourceSyncOutcome
}

/**
 * Compares the original audio of the playing video with the picked audio source and returns the
 * audio delay in milliseconds that lines them up, or [AudioSourceSyncOutcome.Unreliable] when no
 * reliable offset was found.
 */
internal interface AudioSourceSyncAnalyzer {
    suspend fun analyzeAlignment(
        referenceUrl: String,
        referenceHeaders: Map<String, String>,
        targetUrl: String,
        targetHeaders: Map<String, String>,
        durationMs: Long,
        referenceLanguage: String? = null,
        targetLanguage: String? = null,
        timeoutMs: Long = 0L,
    ): AudioSourceSyncOutcome
}

internal expect fun createAudioSourceSyncAnalyzer(): AudioSourceSyncAnalyzer?
