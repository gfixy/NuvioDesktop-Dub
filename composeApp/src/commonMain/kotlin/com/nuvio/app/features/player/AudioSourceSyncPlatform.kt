package com.nuvio.app.features.player

/**
 * Compares the original audio of the playing video with the picked audio source and returns the
 * audio delay in milliseconds that lines them up, or null when no reliable offset was found.
 */
internal interface AudioSourceSyncAnalyzer {
    suspend fun analyzeDelayMs(
        referenceUrl: String,
        referenceHeaders: Map<String, String>,
        targetUrl: String,
        targetHeaders: Map<String, String>,
        durationMs: Long,
        referenceLanguage: String? = null,
        targetLanguage: String? = null,
    ): Int?
}

internal expect fun createAudioSourceSyncAnalyzer(): AudioSourceSyncAnalyzer?
