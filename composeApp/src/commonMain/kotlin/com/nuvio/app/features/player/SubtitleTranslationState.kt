package com.nuvio.app.features.player

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

internal const val DEFAULT_SUBTITLE_TRANSLATION_LANGUAGE = "tr"

internal fun normalizeSubtitleTranslationLanguage(language: String?): String? {
    val raw = language?.trim().orEmpty()
    if (raw.startsWith("__")) return null
    val normalized = normalizeLanguageCode(raw) ?: return null
    return when (normalized) {
        "none",
        "forced",
        "device",
        "und",
        "unk",
        "unknown",
        "original",
        "default",
        -> null
        else -> normalized
    }
}

/** A translated subtitle saved on disk, ready to reuse without translating again. */
data class SavedSubtitleTranslation(
    val sourceKey: String = "",
    val targetLanguage: String = "",
    val language: String = "",
    val title: String = "",
    val sourceLabel: String = "",
    val filePath: String = "",
)

internal fun addonSubtitleTranslationSourceKey(url: String): String =
    "addon:${url.trim()}"

internal fun builtinSubtitleTranslationSourceKey(sourceUrl: String, trackId: String): String =
    "builtin:${fnv1a64Hex(sourceUrl.trim())}:${trackId.trim()}"

/**
 * Stable key for the playing video, so saved translations are still found when the stream URL
 * changes between sessions (signed links, token refreshes, re-adding the same source).
 */
internal fun buildSubtitleTranslationMediaIdentity(
    videoId: String?,
    parentMetaId: String?,
    seasonNumber: Int?,
    episodeNumber: Int?,
    fallbackSourceUrl: String?,
): String {
    val vid = videoId?.trim().orEmpty()
    val parent = parentMetaId?.trim().orEmpty()
    if (vid.isNotEmpty() || parent.isNotEmpty()) {
        return "video=$vid|parent=$parent|s=${seasonNumber ?: -1}|e=${episodeNumber ?: -1}"
    }
    return fallbackSourceUrl?.trim().orEmpty()
}

internal fun fnv1a64Hex(value: String): String {
    var hash = 0xcbf29ce484222325UL.toLong()
    for (character in value) {
        hash = hash xor character.code.toLong()
        hash *= 0x100000001b3L
    }
    return hash.toULong().toString(16).padStart(16, '0')
}

data class SubtitleTranslationStatus(
    val sourceKey: String = "",
    val targetLanguage: String = DEFAULT_SUBTITLE_TRANSLATION_LANGUAGE,
    val isTranslating: Boolean = false,
    val progressPercent: Int = 0,
    val completed: Boolean = false,
    val failed: Boolean = false,
) {
    fun isActiveFor(sourceKey: String, targetLanguage: String): Boolean =
        this.sourceKey == sourceKey &&
            this.targetLanguage == targetLanguage &&
            (isTranslating || completed)

    fun isTranslatingFor(sourceKey: String, targetLanguage: String): Boolean =
        this.sourceKey == sourceKey && this.targetLanguage == targetLanguage && isTranslating
}

internal object SubtitleTranslationState {
    private val _status = MutableStateFlow(SubtitleTranslationStatus())
    val status: StateFlow<SubtitleTranslationStatus> = _status.asStateFlow()

    private val _saved = MutableStateFlow<List<SavedSubtitleTranslation>>(emptyList())
    val saved: StateFlow<List<SavedSubtitleTranslation>> = _saved.asStateFlow()

    @Synchronized
    fun onStarted(sourceKey: String, targetLanguage: String) {
        val language = normalizeSubtitleTranslationLanguage(targetLanguage)
            ?: DEFAULT_SUBTITLE_TRANSLATION_LANGUAGE
        _status.value = SubtitleTranslationStatus(
            sourceKey = sourceKey,
            targetLanguage = language,
            isTranslating = true,
            progressPercent = 0,
            completed = false,
        )
    }

    @Synchronized
    fun onProgress(sourceKey: String, targetLanguage: String, progressPercent: Int) {
        val language = normalizeSubtitleTranslationLanguage(targetLanguage) ?: return
        val current = _status.value
        if (!current.isTranslating || current.targetLanguage != language || current.sourceKey != sourceKey) return
        val progress = progressPercent.coerceIn(0, 100)
        if (progress < current.progressPercent) return
        if (progress == current.progressPercent && progress < 100) return
        _status.value = current.copy(progressPercent = progress)
    }

    @Synchronized
    fun onCompleted(sourceKey: String, targetLanguage: String) {
        val language = normalizeSubtitleTranslationLanguage(targetLanguage) ?: return
        val current = _status.value
        if (!current.isTranslating || current.targetLanguage != language || current.sourceKey != sourceKey) return
        _status.value = current.copy(
            isTranslating = false,
            progressPercent = 100,
            completed = true,
        )
    }

    @Synchronized
    fun onFailed(sourceKey: String, targetLanguage: String) {
        val language = normalizeSubtitleTranslationLanguage(targetLanguage) ?: return
        val current = _status.value
        if (!current.isTranslating || current.targetLanguage != language || current.sourceKey != sourceKey) return
        _status.value = current.copy(
            isTranslating = false,
            progressPercent = 0,
            completed = false,
            failed = true,
        )
    }

    @Synchronized
    fun reset() {
        _status.value = SubtitleTranslationStatus()
    }

    @Synchronized
    fun setSaved(records: List<SavedSubtitleTranslation>) {
        _saved.value = records
    }

    @Synchronized
    fun upsertSaved(record: SavedSubtitleTranslation) {
        _saved.value = _saved.value.filterNot {
            it.sourceKey == record.sourceKey && it.targetLanguage == record.targetLanguage
        } + record
    }
}
