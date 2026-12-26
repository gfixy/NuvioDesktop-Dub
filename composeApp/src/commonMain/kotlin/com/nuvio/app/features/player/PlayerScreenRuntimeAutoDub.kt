package com.nuvio.app.features.player

import com.nuvio.app.core.ui.NuvioToastController
import com.nuvio.app.features.streams.StreamItem
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import nuvio.composeapp.generated.resources.Res
import nuvio.composeapp.generated.resources.player_audio_source_auto_selected
import org.jetbrains.compose.resources.getString

/**
 * Language names and codes that mark a stream title as audio in that language. Streams carry no
 * language field, so the add-on's own title and description text is the only source of truth.
 */
private val AutoDubLanguageKeywords: Map<String, List<String>> = mapOf(
    "tr" to listOf("turkish", "türkçe", "turkce", "türk", "turk", "tr"),
    "en" to listOf("english", "ingilizce", "i̇ngilizce", "eng"),
    "de" to listOf("german", "deutsch", "almanca"),
    "fr" to listOf("french", "français", "francais", "fransızca", "fransizca"),
    "es" to listOf("spanish", "español", "espanol", "ispanyolca"),
    "it" to listOf("italian", "italiano", "italyanca"),
    "pt" to listOf("portuguese", "português", "portugues", "portekizce"),
    "ru" to listOf("russian", "русский", "rusça", "rusca"),
    "ar" to listOf("arabic", "العربية", "arapça", "arapca"),
    "ja" to listOf("japanese", "日本語", "japonca"),
    "ko" to listOf("korean", "한국어", "korece"),
    "zh" to listOf("chinese", "中文", "çince", "cin"),
    "hi" to listOf("hindi", "hintçe", "hintce"),
    "pl" to listOf("polish", "polski", "lehçe", "lehce"),
    "nl" to listOf("dutch", "nederlands", "hollandaca"),
    "sv" to listOf("swedish", "svenska", "isveççe", "isvecce"),
    "no" to listOf("norwegian", "norsk", "norveççe", "norvecce"),
    "nb" to listOf("norwegian", "norsk", "norveççe", "norvecce"),
    "da" to listOf("danish", "dansk", "danca"),
    "fi" to listOf("finnish", "suomi", "fince"),
    "el" to listOf("greek", "ελληνικά", "yunanca"),
    "uk" to listOf("ukrainian", "українська", "ukraynaca"),
    "cs" to listOf("czech", "čeština", "cekce", "çekçe"),
    "hu" to listOf("hungarian", "magyar", "macarca"),
    "ro" to listOf("romanian", "română", "romence"),
    "bg" to listOf("bulgarian", "български", "bulgarca"),
    "sr" to listOf("serbian", "srpski", "sırpça", "sirpca"),
    "az" to listOf("azerbaijani", "azərbaycan", "azerbaycanca"),
    "fa" to listOf("persian", "farsi", "farsça", "farsa"),
    "id" to listOf("indonesian", "endonezce"),
    "th" to listOf("thai", "tayca"),
    "vi" to listOf("vietnamese", "vietnamca"),
    "he" to listOf("hebrew", "ibranice"),
    "iw" to listOf("hebrew", "ibranice"),
)

/** Words that say the audio of a stream is a dub. */
private val AutoDubMarkers = listOf("dublaj", "dub", "dubbed", "dublado", "doblaje", "дубляж", "синхрон", "multi")

/** Words that say the stream only adds subtitles in that language, not audio. */
private val AutoDubSubtitleMarkers = listOf("altyazı", "altyazi", "subtitle", "subtitles", "subbed", "hardsub", "vostfr")

internal fun autoDubLanguageKeywords(languageCode: String): List<String> =
    AutoDubLanguageKeywords[normalizeLanguageCode(languageCode)].orEmpty()

private fun String.containsWholeWord(word: String): Boolean {
    var from = 0
    while (true) {
        val index = indexOf(word, from)
        if (index < 0) return false
        val before = if (index > 0) this[index - 1] else null
        val afterIndex = index + word.length
        val after = if (afterIndex < length) this[afterIndex] else null
        val startsClean = before == null || !before.isLetterOrDigit()
        val endsClean = after == null || !after.isLetterOrDigit()
        if (startsClean && endsClean) return true
        from = index + 1
    }
}

/**
 * How well [this] stream can be the dub audio source in [targetLanguage]; 0 when it cannot.
 * A subtitle-only release is rejected; a release that names the language as a dub scores higher
 * than one that only names the language.
 */
internal fun StreamItem.autoDubScore(targetLanguage: String): Int {
    if (!canBePlayerAudioSource()) return 0
    val text = listOfNotNull(name, title, description, behaviorHints.filename).joinToString(" ").lowercase()
    if (text.isBlank()) return 0
    val keywords = autoDubLanguageKeywords(targetLanguage)
    if (keywords.isEmpty()) return 0
    if (keywords.none { text.containsWholeWord(it) }) return 0
    val hasDubWord = AutoDubMarkers.any { text.contains(it) }
    val hasSubtitleWord = AutoDubSubtitleMarkers.any { text.contains(it) }
    if (hasSubtitleWord && !hasDubWord) return 0
    return if (hasDubWord) 15 else 10
}

/** The language the stream text names for its audio, or null when it names none. */
internal fun StreamItem.detectedAudioLanguageCode(): String? {
    val text = listOfNotNull(name, title, description, behaviorHints.filename).joinToString(" ").lowercase()
    if (text.isBlank()) return null
    if (AutoDubSubtitleMarkers.any { text.contains(it) } && AutoDubMarkers.none { text.contains(it) }) return null
    return AutoDubLanguageKeywords.keys.firstOrNull { code ->
        autoDubLanguageKeywords(code).any { text.containsWholeWord(it) }
    }
}

/** True when the stream text marks its audio as a dub. */
internal fun StreamItem.audioTextHasDubMarker(): Boolean =
    AutoDubMarkers.any { marker ->
        listOfNotNull(name, title, description, behaviorHints.filename).joinToString(" ").lowercase().contains(marker)
    }

internal fun StreamItem.audioSourceFallbackLabel(): String {
    val addon = addonName.trim()
    fun clean(raw: String?): String {
        var value = raw.orEmpty().trim()
        if (value.isBlank()) return ""
        if (addon.isNotBlank()) {
            value = value.replace(addon, "", ignoreCase = true)
        }
        return value
            .replace(Regex("\\s+"), " ")
            .trim(' ', '|', ':', '·', '•', '-', '–', '—', ',')
    }
    val filename = behaviorHints.filename
        ?.substringBefore('?')
        ?.substringAfterLast('/')
        ?.substringBeforeLast('.')
        ?.replace('_', ' ')
    clean(filename).takeIf { it.isNotBlank() }?.let { return it }
    clean(streamLabel).takeIf { it.isNotBlank() }?.let { return it }
    return description
        ?.lineSequence()
        ?.map { clean(it) }
        ?.firstOrNull { it.isNotBlank() }
        .orEmpty()
}

/**
 * The language of the external audio file loaded as the audio source. Uses the selected external
 * track's own language when mpv reports one, then the dub language setting and the source text.
 */
internal fun PlayerScreenRuntime.activeAudioSourceLanguageCode(): String? {
    fun usableLanguage(raw: String?): String? =
        normalizeLanguageCode(raw)?.takeUnless { it == "und" || it == "unknown" }

    val selectedExternalLanguage = audioTracks
        .firstOrNull { it.isExternal && it.isSelected }
        ?.language
        ?.let(::usableLanguage)
    val activeSourceLanguage = activeAudioSourceStream
        ?.detectedAudioLanguageCode()
        ?.let(::usableLanguage)
    val configuredDubLanguage = normalizeLanguageCode(playerSettingsUiState.autoDubLanguage)
        ?.takeUnless { it == "und" || it == "unknown" }
    val anyExternalLanguage = audioTracks
        .firstOrNull { it.isExternal }
        ?.language
        ?.let(::usableLanguage)
    return selectedExternalLanguage ?: activeSourceLanguage ?: configuredDubLanguage ?: anyExternalLanguage
}

/** Turns the dub search on for the dub language, or off when it is already on. */
internal fun PlayerScreenRuntime.toggleAutoDubFromControls() {
    if (normalizeLanguageCode(playerSettingsUiState.autoDubLanguage) != null) {
        autoDubJob?.cancel()
        autoDubJob = null
        PlayerSettingsRepository.setAutoDubLanguage(null)
        playerSettingsUiState = playerSettingsUiState.copy(autoDubLanguage = null)
        return
    }
    val language = normalizeLanguageCode(playerSettingsUiState.subtitleTranslationLanguage)
        ?: DEFAULT_SUBTITLE_TRANSLATION_LANGUAGE
    PlayerSettingsRepository.setAutoDubLanguage(language)
    playerSettingsUiState = playerSettingsUiState.copy(autoDubLanguage = language)
    autoDubAttemptedKey = null
    startAutoDubIfNeeded()
}

/**
 * Picks the best embedded dub track in [targetLanguage], the way the fork ranks its default
 * track: the language must match by tag, name or id (localized names such as "Türkçe" included),
 * commentary and audio description tracks are skipped, and a track marked as a dub wins over an
 * unmarked one; then the lossless track, then the one with the most channels.
 */
internal fun pickEmbeddedDubTrack(
    audioTracks: List<AudioTrack>,
    targetLanguage: String,
): AudioTrack? {
    val keywords = autoDubLanguageKeywords(targetLanguage)
    fun matchesLanguage(track: AudioTrack): Boolean {
        if (audioTrackMatchesLanguage(track, targetLanguage)) return true
        val text = listOfNotNull(track.label, track.id).joinToString(" ").lowercase()
        return keywords.any { text.containsWholeWord(it) }
    }
    fun hasDubMarker(track: AudioTrack): Boolean {
        val text = listOfNotNull(track.label, track.id).joinToString(" ").lowercase()
        return AutoDubMarkers.any { text.contains(it) }
    }
    return audioTracks
        .filter(::matchesLanguage)
        .filterNot { it.isCommentaryAudio() }
        .maxWithOrNull(
            compareBy<AudioTrack> { track -> if (hasDubMarker(track)) 1 else 0 }
                .thenBy { it.losslessTier() ?: 0 }
                .thenBy { it.channelCount ?: 0 },
        )
}

/** Resolution class named in a stream's text, higher is better; 0 when it names none. */
internal fun autoDubStreamQualityRank(text: String): Int {
    val lower = text.lowercase()
    return when {
        lower.containsWholeWord("2160p") || lower.containsWholeWord("4k") || lower.containsWholeWord("uhd") -> 4
        lower.containsWholeWord("1440p") || lower.containsWholeWord("2k") -> 3
        lower.containsWholeWord("1080p") -> 2
        lower.containsWholeWord("720p") -> 1
        else -> 0
    }
}

/**
 * Called from [refreshTracks] when the player has listed the audio tracks. Uses the video's own
 * track when it is in the auto dub language; otherwise picks a matching dub stream of the same
 * title as the audio source. Runs once per playback.
 */
internal fun PlayerScreenRuntime.startAutoDubIfNeeded() {
    val targetLanguage = normalizeLanguageCode(playerSettingsUiState.autoDubLanguage) ?: return
    if (
        targetLanguage == AudioLanguageOption.DEFAULT ||
        targetLanguage == AudioLanguageOption.DEVICE ||
        targetLanguage == AudioLanguageOption.ORIGINAL
    ) return
    if (activeSourceAudioUrl != null) return
    if (audioTracks.isEmpty()) return
    if (autoDubJob?.isActive == true) return
    val playbackKey = activePlaybackKey
    val attemptKey = listOf(
        targetLanguage,
        playbackKey.sourceIdentity,
        playbackKey.videoId.orEmpty(),
        playbackKey.seasonNumber?.toString().orEmpty(),
        playbackKey.episodeNumber?.toString().orEmpty(),
    ).joinToString("|")
    if (autoDubAttemptedKey == attemptKey) return
    autoDubAttemptedKey = attemptKey

    val embedded = pickEmbeddedDubTrack(audioTracks, targetLanguage)
    if (embedded != null) {
        if (selectedAudioIndex != embedded.index) {
            isUserExplicitAudioSelection = true
            preferredAudioSelectionApplied = true
            selectedAudioIndex = embedded.index
            playerController?.selectAudioTrack(embedded.index)
        }
        return
    }

    val videoId = activeVideoId ?: return
    val requestType = contentType ?: parentMetaType
    autoDubJob = scope.launch {
        val candidate = findAutoDubStream(
            targetLanguage = targetLanguage,
            type = requestType,
            videoId = videoId,
        ) ?: return@launch
        if (activePlaybackKey != playbackKey) return@launch
        if (activeSourceAudioUrl != null) return@launch
        if (normalizeLanguageCode(playerSettingsUiState.autoDubLanguage) != targetLanguage) return@launch
        selectPlayerAudioSource(candidate)
        if (activeSourceAudioUrl != null) {
            NuvioToastController.show(
                getString(Res.string.player_audio_source_auto_selected, candidate.streamLabel),
            )
        }
    }
}

private suspend fun PlayerScreenRuntime.findAutoDubStream(
    targetLanguage: String,
    type: String,
    videoId: String,
): StreamItem? {
    PlayerStreamsRepository.loadSources(
        type = type,
        videoId = videoId,
        season = activeSeasonNumber,
        episode = activeEpisodeNumber,
        parentMetaId = parentMetaId,
    )
    val streams = awaitPlayerStreamsForAutoDub()
    val activeKey = activeStream?.playerSourceIdentityKey()
    val activeUrl = activeSourceUrl
    val scored = streams
        .asSequence()
        .filter { stream ->
            val key = stream.playerSourceIdentityKey()
            (key == null || key != activeKey) && stream.playableDirectUrl != activeUrl
        }
        .map { stream -> stream to stream.autoDubScore(targetLanguage) }
        .filter { (_, score) -> score > 0 }
        .toList()
    if (scored.isEmpty()) return null
    // A marked dub still beats an unmarked one; among equal scores the fork's quality order
    // decides: the higher resolution named in the text, then the bigger file.
    val topScore = scored.maxOf { it.second }
    return scored
        .filter { it.second == topScore }
        .maxWithOrNull(
            compareBy<Pair<StreamItem, Int>> { (stream, _) ->
                autoDubStreamQualityRank(
                    listOfNotNull(
                        stream.name,
                        stream.title,
                        stream.description,
                        stream.behaviorHints.filename,
                    ).joinToString(" "),
                )
            }.thenBy { (stream, _) -> stream.behaviorHints.videoSize ?: 0L },
        )
        ?.first
}

private suspend fun PlayerScreenRuntime.awaitPlayerStreamsForAutoDub(): List<StreamItem> {
    repeat(40) {
        val state = PlayerStreamsRepository.sourceState.value
        val streams = state.allStreams
        if (streams.isNotEmpty()) return streams
        if (!state.isAnyLoading && (state.groups.isNotEmpty() || state.emptyStateReason != null)) {
            return streams
        }
        delay(300)
    }
    return PlayerStreamsRepository.sourceState.value.allStreams
}
