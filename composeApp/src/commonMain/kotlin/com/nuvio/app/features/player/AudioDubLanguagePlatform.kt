package com.nuvio.app.features.player

import com.nuvio.app.features.streams.StreamItem

/**
 * Checks which language is really spoken in an audio file picked as a dub. The desktop
 * implementation decodes a few clips with libmpv and asks a multilingual speech model.
 */
internal interface AudioDubLanguageVerifier {
    /**
     * Detects the spoken language of [url], cached per [cacheKey] so the same file is never
     * checked twice. Returns null when the language cannot be checked now (for example while
     * the model is still downloading).
     */
    suspend fun detectLanguage(
        cacheKey: String,
        url: String,
        headers: Map<String, String>,
        durationMs: Long,
        timeoutMs: Long = 0L,
    ): String?
}

/** Starts downloading the speech model when the automatic dub feature is enabled. */
internal expect fun ensureAutoDubLanguageModel()

internal expect fun createAudioDubLanguageVerifier(): AudioDubLanguageVerifier?

/**
 * True only when the speech model detected [targetLanguage]. A null detection means the model was
 * not ready yet and keeps the dub; "und" (clips disagree or too little speech) rejects it so the
 * next candidate is tried. `unknown`/`none` are rejected as well.
 */
internal fun audioDubLanguageAccepted(detectedLanguage: String?, targetLanguage: String): Boolean {
    val detected = normalizeLanguageCode(detectedLanguage) ?: return true
    if (detected == "und" || detected == "unknown" || detected == "none") return false
    val target = normalizeLanguageCode(targetLanguage)
        ?.takeUnless { it == "und" || it == "unknown" }
        ?: return true
    return detected == target
}

/**
 * Stable identity of a candidate audio file for the dub-language cache. The video identity keeps
 * episodes apart; the stream's content identity (video hash, info hash, filename) is preferred
 * over a URL that may be signed or expire.
 */
internal fun autoDubLanguageCacheKey(videoIdentity: String, stream: StreamItem): String {
    val identity = stream.playerSourceIdentityKey()
    val contentKey = when {
        !stream.behaviorHints.videoHash.isNullOrBlank() ->
            "hash:${stream.behaviorHints.videoHash}:${stream.behaviorHints.videoSize ?: ""}:${stream.behaviorHints.filename.orEmpty()}"
        !identity.isNullOrBlank() && !identity.startsWith("url:") -> identity
        else -> listOf(
            stream.addonId,
            stream.addonName,
            stream.behaviorHints.videoSize?.toString().orEmpty(),
            stream.behaviorHints.filename.orEmpty(),
            stream.streamLabel,
            stream.streamSubtitle.orEmpty(),
            identity.orEmpty(),
        ).joinToString("|")
    }
    return "$videoIdentity|$contentKey"
}
