package com.nuvio.app.features.player

import com.nuvio.app.core.ui.NuvioToastController
import com.nuvio.app.features.streams.StreamItem
import com.nuvio.app.features.streams.StreamsRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import nuvio.composeapp.generated.resources.Res
import nuvio.composeapp.generated.resources.player_audio_source_auto_selected
import nuvio.composeapp.generated.resources.player_audio_source_wrong_language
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
    "zh" to listOf("chinese", "中文", "çince", "cince"),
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

/** Words that say the audio of a stream is a dub. Matched as whole words, never as substrings. */
private val AutoDubMarkers = listOf(
    "dublaj", "dublajlı", "dublajli", "dub", "dubbed", "dubbing", "dublado", "doblaje",
    "multi", "дубляж", "синхрон",
)

/** Words that say the stream only adds subtitles in that language, not audio. */
private val AutoDubSubtitleMarkers = listOf(
    "altyazı", "altyazılı", "altyazi", "altyazili", "subtitle", "subtitles",
    "subbed", "sub", "subs", "hardsub", "softsub", "vostfr", "multisub", "multisubs",
    "multisubtitle", "multisubtitles",
)

private val AutoDubMarkerTokens: Set<String> = AutoDubMarkers.toSet()
private val AutoDubSubtitleMarkerTokens: Set<String> = AutoDubSubtitleMarkers.toSet()

/**
 * Turkish releases often write only "Dublaj" or "Dublajlı" without the language name. The word
 * then means a Turkish dub, unless the text names another language ("Almanca Dublaj").
 */
private val AutoDubTurkishDubWords = listOf("dublaj", "dublajlı", "dublajli")
private val AutoDubTurkishDubTokenSet: Set<String> = AutoDubTurkishDubWords.toSet()

private val AutoDubWordPattern = Regex("[\\p{L}\\p{M}\\p{N}]+")

private val AutoDubLanguageKeywordTokens: Set<String> =
    AutoDubLanguageKeywords.values.flatten().toSet()

/** While the film plays, how long to wait after a finished search before searching again. */
private const val AutoDubBackgroundSearchRetryMs = 20_000L

/** Poll interval of the background dub search. */
private const val AutoDubSearchPollMs = 500L

/** How long to wait for every add-on to finish before picking from the streams already listed. */
private const val AutoDubSourceLoadingTimeoutMs = 20_000L

/** How long the best candidate must stay the best before its audio is loaded. */
private const val AutoDubCandidateSettleRounds = 5

/** How many recent "language|addon" dub addons are remembered. */
internal const val AutoDubPreferredAddonLimit = 24

private enum class AutoDubWordRole { Audio, Subtitle, None }

private fun String.autoDubTokens(): List<String> =
    AutoDubWordPattern.findAll(lowercase()).map { it.value }.toList()

private fun isAutoDubLanguageToken(token: String): Boolean =
    token in AutoDubLanguageKeywordTokens

private fun isAutoDubDubToken(token: String): Boolean =
    token in AutoDubMarkerTokens

/** "multi" is a dub marker, except in "multi sub(s)", which is subtitle only. */
private fun List<String>.isAutoDubDubTokenAt(index: Int): Boolean {
    val token = getOrNull(index) ?: return false
    if (!isAutoDubDubToken(token)) return false
    if (token == "multi") {
        val next = getOrNull(index + 1)
        if (next != null && isAutoDubSubtitleToken(next)) return false
    }
    return true
}

private fun isAutoDubSubtitleToken(token: String): Boolean =
    token in AutoDubSubtitleMarkerTokens

/**
 * Tells whether a language word names the audio language or only a subtitle language, by the
 * marker word next to it: "Almanca Dublaj Türkçe Altyazılı" has German audio, Turkish subtitles.
 * A dub marker after a language belongs to the language before it, not to the one after it.
 */
private fun autoDubWordRole(tokens: List<String>, index: Int): AutoDubWordRole {
    val next = tokens.getOrNull(index + 1)
    if (next != null && isAutoDubSubtitleToken(next)) return AutoDubWordRole.Subtitle
    if (next != null && tokens.isAutoDubDubTokenAt(index + 1)) return AutoDubWordRole.Audio
    val previous = tokens.getOrNull(index - 1)
    if (previous != null && isAutoDubSubtitleToken(previous)) return AutoDubWordRole.Subtitle
    if (previous != null && tokens.isAutoDubDubTokenAt(index - 1)) {
        val beforePrevious = tokens.getOrNull(index - 2)
        if (beforePrevious == null || !isAutoDubLanguageToken(beforePrevious)) {
            return AutoDubWordRole.Audio
        }
    }
    return AutoDubWordRole.None
}

private fun List<String>.autoDubAudioLanguageCodes(): Set<String> {
    val codes = LinkedHashSet<String>()
    forEachIndexed { index, token ->
        if (autoDubWordRole(this, index) != AutoDubWordRole.Audio) return@forEachIndexed
        AutoDubLanguageKeywords.forEach { (code, words) ->
            if (token in words) codes += code
        }
    }
    return codes
}

/** How many found dub picks are remembered for the next open of the same episode. */
private const val AutoDubPickMemoryLimit = 200

/** Remembered pick identity per title and episode; the pick is looked up again in the fresh list. */
private val AutoDubRememberedPicks = mutableMapOf<String, String>()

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
 * True when the audio track itself says it is in another language than [targetLanguage].
 * A track with no usable language tag is judged by its label only when the label clearly
 * names another language; an unknown track is never rejected.
 */
internal fun audioTrackTargetLanguageMismatch(track: AudioTrack, targetLanguage: String): Boolean {
    val target = normalizeLanguageCode(targetLanguage) ?: return false
    val trackLanguage = normalizeLanguageCode(track.language)
        ?.takeUnless { it == "und" || it == "unknown" }
    if (trackLanguage != null) {
        return trackLanguage != target && !audioTrackMatchesLanguage(track, target)
    }
    val text = listOfNotNull(track.label, track.id).joinToString(" ").lowercase()
    if (text.isBlank()) return false
    val tokens = text.autoDubTokens()
    if (autoDubLanguageKeywords(target).any { text.containsWholeWord(it) }) return false
    if (target == "tr" && tokens.any { it in AutoDubTurkishDubTokenSet } && !text.hasOtherLanguageThan("tr")) return false
    return AutoDubLanguageKeywords.any { (code, words) ->
        code != target && words.any { text.containsWholeWord(it) }
    }
}

/** True when [text] names [targetLanguage] as its audio language. */
private fun autoDubTextMatchesLanguage(text: String, targetLanguage: String): Boolean {
    val languageCode = normalizeLanguageCode(targetLanguage) ?: return false
    val targetKeywords = autoDubLanguageKeywords(languageCode)
    if (targetKeywords.isEmpty()) return false
    val tokens = text.autoDubTokens()
    val targetNamed = tokens.any { it in targetKeywords }
    val targetDubWord = languageCode == "tr" && tokens.any { it in AutoDubTurkishDubTokenSet }
    if (!targetNamed && !targetDubWord) return false

    val audioCodes = tokens.autoDubAudioLanguageCodes()
    if (audioCodes.any { it != languageCode }) {
        // Another language is clearly the audio language ("Almanca Dublaj", "English Dub"):
        // the target only wins when it is also named as an audio language.
        return languageCode in audioCodes
    }
    if (targetDubWord && !targetNamed) return true
    // A language named next to a subtitle word only is a subtitle language, not audio.
    val targetRoles = tokens.withIndex()
        .filter { it.value in targetKeywords }
        .map { autoDubWordRole(tokens, it.index) }
    if (targetRoles.isNotEmpty() && targetRoles.none { it != AutoDubWordRole.Subtitle }) return false
    return true
}

private fun StreamItem.autoDubTextLowercase(): String =
    listOfNotNull(name, title, description, behaviorHints.filename).joinToString(" ").lowercase()

/**
 * How well [this] stream can be the dub audio source in [targetLanguage]; 0 when it cannot.
 * A subtitle-only release is rejected; a release that names the language as a dub scores higher
 * than one that only names the language.
 */
internal fun StreamItem.autoDubScore(targetLanguage: String): Int {
    if (!canBePlayerAudioSource()) return 0
    val text = autoDubTextLowercase()
    if (text.isBlank()) return 0
    if (autoDubLanguageKeywords(targetLanguage).isEmpty()) return 0
    if (!autoDubTextMatchesLanguage(text, targetLanguage)) return 0
    val tokens = text.autoDubTokens()
    val hasDubWord = tokens.indices.any { tokens.isAutoDubDubTokenAt(it) }
    val hasSubtitleWord = tokens.any(::isAutoDubSubtitleToken)
    if (hasSubtitleWord && !hasDubWord) return 0
    return if (hasDubWord) 15 else 10
}

/** The language the stream text names for its audio, or null when it names none. */
internal fun StreamItem.detectedAudioLanguageCode(): String? {
    val text = autoDubTextLowercase()
    if (text.isBlank()) return null
    val tokens = text.autoDubTokens()
    val hasDubWord = tokens.indices.any { tokens.isAutoDubDubTokenAt(it) }
    if (tokens.any(::isAutoDubSubtitleToken) && !hasDubWord) return null
    val audioCodes = tokens.autoDubAudioLanguageCodes()
    AutoDubLanguageKeywords.keys.firstOrNull { it in audioCodes }?.let { return it }
    AutoDubLanguageKeywords.keys
        .firstOrNull { code ->
            autoDubLanguageKeywords(code).any { keyword -> tokens.any { it == keyword } }
        }
        ?.let { code ->
            val roles = tokens.withIndex()
                .filter { it.value in autoDubLanguageKeywords(code) }
                .map { autoDubWordRole(tokens, it.index) }
            if (roles.any { it != AutoDubWordRole.Subtitle }) return code
        }
    if (tokens.any { it in AutoDubTurkishDubTokenSet } && !text.hasOtherLanguageThan("tr")) return "tr"
    return null
}

private fun String.hasOtherLanguageThan(trCode: String): Boolean =
    AutoDubLanguageKeywords.any { (code, words) ->
        code != trCode && words.any { containsWholeWord(it) }
    }

/** True when the stream text marks its audio as a dub. */
internal fun StreamItem.audioTextHasDubMarker(): Boolean {
    val tokens = autoDubTextLowercase().autoDubTokens()
    return tokens.indices.any { tokens.isAutoDubDubTokenAt(it) }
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
    val anyExternalLanguage = audioTracks
        .firstOrNull { it.isExternal }
        ?.language
        ?.let(::usableLanguage)
    // The wanted dub language is a wish, not evidence: never label an unknown file with it.
    return selectedExternalLanguage ?: activeSourceLanguage ?: anyExternalLanguage
}

/** Addon names that supplied a dub in [languageCode], the most recent first. */
internal fun autoDubPreferredAddonNames(entries: List<String>, languageCode: String): List<String> {
    val language = normalizeLanguageCode(languageCode) ?: return emptyList()
    val prefix = "$language|"
    return entries
        .mapNotNull { entry ->
            val trimmed = entry.trim()
            if (!trimmed.startsWith(prefix)) return@mapNotNull null
            trimmed.removePrefix(prefix).trim().takeIf { it.isNotEmpty() }
        }
        .distinctBy { it.lowercase() }
}

/** Moves "language|addon" to the front of the remembered dub addons and caps the list. */
internal fun recordPreferredDubAddon(
    entries: List<String>,
    languageCode: String,
    addonName: String,
): List<String> {
    val language = normalizeLanguageCode(languageCode) ?: return entries
    val addon = addonName.trim().takeIf { it.isNotEmpty() } ?: return entries
    val entry = "$language|$addon"
    return buildList {
        add(entry)
        entries.forEach { existing ->
            val trimmed = existing.trim()
            if (trimmed.isEmpty()) return@forEach
            if (trimmed.equals(entry, ignoreCase = true)) return@forEach
            add(trimmed)
        }
    }.take(AutoDubPreferredAddonLimit)
}

/** Lower is better; [Int.MAX_VALUE] when the addon has not supplied a dub before. */
internal fun autoDubPreferredAddonRank(addonName: String, preferredNames: List<String>): Int {
    val name = addonName.trim()
    if (name.isEmpty()) return Int.MAX_VALUE
    val index = preferredNames.indexOfFirst { it.equals(name, ignoreCase = true) }
    return if (index >= 0) index else Int.MAX_VALUE
}

/** Turns the dub search on for the dub language, or off when it is already on. */
internal fun PlayerScreenRuntime.toggleAutoDubFromControls() {
    setAutoDubEnabledFromControls(normalizeLanguageCode(playerSettingsUiState.autoDubLanguage) == null)
}

/** Enables or disables automatic dub search from the player controls and audio panel. */
internal fun PlayerScreenRuntime.setAutoDubEnabledFromControls(enabled: Boolean) {
    if (!hasCoroutineScope()) {
        if (enabled) {
            val language = normalizeLanguageCode(playerSettingsUiState.autoDubLanguage)
                ?: normalizeLanguageCode(playerSettingsUiState.subtitleTranslationLanguage)
                ?: DEFAULT_SUBTITLE_TRANSLATION_LANGUAGE
            PlayerSettingsRepository.setAutoDubLanguage(language)
            playerSettingsUiState = playerSettingsUiState.copy(autoDubLanguage = language)
        } else {
            PlayerSettingsRepository.setAutoDubLanguage(null)
            playerSettingsUiState = playerSettingsUiState.copy(autoDubLanguage = null)
        }
        return
    }
    if (!enabled) {
        autoDubJob?.cancel()
        autoDubJob = null
        autoDubJobKey = null
        autoDubSearching = false
        PlayerSettingsRepository.setAutoDubLanguage(null)
        playerSettingsUiState = playerSettingsUiState.copy(autoDubLanguage = null)
        return
    }
    val language = normalizeLanguageCode(playerSettingsUiState.autoDubLanguage)
        ?: normalizeLanguageCode(playerSettingsUiState.subtitleTranslationLanguage)
        ?: DEFAULT_SUBTITLE_TRANSLATION_LANGUAGE
    PlayerSettingsRepository.setAutoDubLanguage(language)
    playerSettingsUiState = playerSettingsUiState.copy(autoDubLanguage = language)
    ensureAutoDubLanguageModel()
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
        if (keywords.any { text.containsWholeWord(it) }) return true
        val tokens = text.autoDubTokens()
        return normalizeLanguageCode(targetLanguage) == "tr" &&
            tokens.any { it in AutoDubTurkishDubTokenSet } &&
            !text.hasOtherLanguageThan("tr")
    }
    fun hasDubMarker(track: AudioTrack): Boolean {
        val text = listOfNotNull(track.label, track.id).joinToString(" ").lowercase()
        val tokens = text.autoDubTokens()
        return tokens.indices.any { tokens.isAutoDubDubTokenAt(it) }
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

/**
 * The best track of the video's own audio: a track marked as a dub first, then the lossless one,
 * then the one with the most channels; commentary and audio description tracks are skipped.
 */
internal fun pickBestAudioTrack(tracks: List<AudioTrack>): AudioTrack? {
    if (tracks.isEmpty()) return null
    val main = tracks.filterNot { it.isCommentaryAudio() }.ifEmpty { tracks }
    fun hasDubMarker(track: AudioTrack): Boolean {
        val text = listOfNotNull(track.label, track.id).joinToString(" ").lowercase()
        val tokens = text.autoDubTokens()
        return tokens.indices.any { tokens.isAutoDubDubTokenAt(it) }
    }
    return main.maxWithOrNull(
        compareBy<AudioTrack> { if (hasDubMarker(it)) 1 else 0 }
            .thenBy { it.losslessTier() ?: 0 }
            .thenBy { it.channelCount ?: 0 },
    )
}

internal fun pickBestEmbeddedAudioTrack(audioTracks: List<AudioTrack>): AudioTrack? =
    pickBestAudioTrack(audioTracks.filterNot { it.isExternal })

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

/** One dub stream candidate with the facts the pick and its later replacement compare. */
internal data class AutoDubCandidate(
    val stream: StreamItem,
    val score: Int,
    val resolutionMatch: Boolean,
    val resolution: Int,
    val videoSize: Long,
    val remembered: Boolean,
    /** Rank of the addon among remembered dub suppliers; [Int.MAX_VALUE] when never seen. */
    val preferredAddonRank: Int = Int.MAX_VALUE,
)

/**
 * Negative when [a] is the better pick. An addon that supplied a dub before wins after the score,
 * then the resolution matching the video; the remembered pick only breaks a tie.
 */
internal fun compareAutoDubCandidates(a: AutoDubCandidate, b: AutoDubCandidate): Int {
    if (a.score != b.score) return b.score.compareTo(a.score)
    if (a.preferredAddonRank != b.preferredAddonRank) {
        return a.preferredAddonRank.compareTo(b.preferredAddonRank)
    }
    if (a.resolutionMatch != b.resolutionMatch) return if (a.resolutionMatch) -1 else 1
    if (a.resolution != b.resolution) return b.resolution.compareTo(a.resolution)
    if (a.remembered != b.remembered) return if (a.remembered) -1 else 1
    return 0
}

/** True when [this] candidate is worth switching the audio source to over [applied]. */
internal fun AutoDubCandidate.isMeaningfullyBetterThan(applied: AutoDubCandidate?): Boolean =
    applied == null || compareAutoDubCandidates(this, applied) < 0

/**
 * The best dub candidate in [streams] for [targetLanguage], skipping the stream playing now.
 * A marked dub beats an unmarked one; among equal scores the higher resolution wins, then the
 * resolution matching the stream playing now, then the remembered pick, then the bigger file.
 */
internal fun pickAutoDubCandidate(
    streams: List<StreamItem>,
    targetLanguage: String,
    activeStream: StreamItem?,
    rememberedIdentity: String? = null,
    preferredDubAddons: List<String> = emptyList(),
): AutoDubCandidate? {
    val activeKey = activeStream?.playerSourceIdentityKey()
    val activeUrl = activeStream?.playableDirectUrl
    val activeResolution = activeStream?.let { stream ->
        listOfNotNull(stream.name, stream.title, stream.description, stream.behaviorHints.filename)
            .joinToString(" ")
            .let(::autoDubStreamQualityRank)
    } ?: 0
    return streams
        .asSequence()
        .filter { stream ->
            val key = stream.playerSourceIdentityKey()
            (key == null || key != activeKey) && stream.playableDirectUrl != activeUrl
        }
        .mapNotNull { stream ->
            val score = stream.autoDubScore(targetLanguage)
            if (score <= 0) return@mapNotNull null
            val text = listOfNotNull(stream.name, stream.title, stream.description, stream.behaviorHints.filename)
                .joinToString(" ")
            val resolution = autoDubStreamQualityRank(text)
            AutoDubCandidate(
                stream = stream,
                score = score,
                resolutionMatch = activeResolution > 0 && resolution == activeResolution,
                resolution = resolution,
                videoSize = stream.behaviorHints.videoSize ?: 0L,
                remembered = rememberedIdentity != null && stream.playerSourceIdentityKey() == rememberedIdentity,
                preferredAddonRank = autoDubPreferredAddonRank(stream.addonName, preferredDubAddons),
            )
        }
        .maxWithOrNull(
            Comparator { a, b ->
                val byQuality = compareAutoDubCandidates(a, b)
                // compareAutoDubCandidates is negative when a is better; maxWith wants the opposite.
                if (byQuality != 0) -byQuality else a.videoSize.compareTo(b.videoSize)
            },
        )
}

private fun PlayerScreenRuntime.autoDubMemoryKey(
    targetLanguage: String,
    requestType: String,
    videoId: String,
): String = listOf(
    normalizeLanguageCode(targetLanguage).orEmpty(),
    requestType,
    videoId,
    activeSeasonNumber?.toString().orEmpty(),
    activeEpisodeNumber?.toString().orEmpty(),
).joinToString("|")

private fun rememberAutoDubPick(key: String, identity: String) {
    AutoDubRememberedPicks[key] = identity
    if (AutoDubRememberedPicks.size > AutoDubPickMemoryLimit) {
        AutoDubRememberedPicks.remove(AutoDubRememberedPicks.keys.firstOrNull() ?: return)
    }
}

/**
 * Streams already loaded for the title and episode: the stream list the viewer picked the playing
 * stream from, and the player's own source list. Both let the dub be picked without a new search.
 */
private fun PlayerScreenRuntime.autoDubReadyStreams(
    requestType: String,
    videoId: String,
): List<StreamItem> {
    val fromStreamScreen = StreamsRepository.streamsFor(
        type = requestType,
        videoId = videoId,
        season = activeSeasonNumber,
        episode = activeEpisodeNumber,
    )
    val fromPlayerSources = PlayerStreamsRepository.streamsFor(
        type = requestType,
        videoId = videoId,
        season = activeSeasonNumber,
        episode = activeEpisodeNumber,
    )
    val prefetched = nextEpisodeDubStreams(
        nextEpisodeDubPrefetchKey(
            targetLanguage = playerSettingsUiState.autoDubLanguage,
            requestType = requestType,
            videoId = videoId,
            seasonNumber = activeSeasonNumber,
            episodeNumber = activeEpisodeNumber,
        ),
    )
    return (fromStreamScreen + fromPlayerSources + prefetched)
        .distinctBy { stream -> stream.playerSourceIdentityKey() ?: stream.streamLabel }
}

/**
 * Starts the shared source search as soon as playback begins when auto dub is on, so the film
 * plays while the dub search runs and the sources panel uses the same results.
 */
internal fun PlayerScreenRuntime.prepareAutoDubSourceSearchIfNeeded() {
    val targetLanguage = normalizeLanguageCode(playerSettingsUiState.autoDubLanguage) ?: return
    if (
        targetLanguage == AudioLanguageOption.DEFAULT ||
        targetLanguage == AudioLanguageOption.DEVICE ||
        targetLanguage == AudioLanguageOption.ORIGINAL
    ) return
    if (activeSourceAudioUrl != null) return
    ensureAutoDubLanguageModel()
    startAutoDubIfNeeded()
}

/**
 * Called from [refreshTracks] and when playback starts. Uses the video's own track when it is in
 * the auto dub language; otherwise searches all add-ons in the background, waits for the search
 * to finish before loading a dub, lets a candidate settle so a better one can still arrive,
 * replaces the loaded dub with a better one, and retries after a finished search when no dub was
 * found yet. The viewer's own audio source is never replaced.
 */
internal fun PlayerScreenRuntime.startAutoDubIfNeeded() {
    if (!hasCoroutineScope()) return
    val targetLanguage = normalizeLanguageCode(playerSettingsUiState.autoDubLanguage) ?: return
    if (
        targetLanguage == AudioLanguageOption.DEFAULT ||
        targetLanguage == AudioLanguageOption.DEVICE ||
        targetLanguage == AudioLanguageOption.ORIGINAL
    ) return
    if (activeSourceAudioUrl != null) return
    // The video's own tracks may arrive in more than one scan; the dub pick is cheap and stays
    // checked, so a late dub track still wins over the first partial list.
    val embedded = if (audioTracks.isNotEmpty()) {
        pickEmbeddedDubTrack(audioTracks.filterNot { it.isExternal }, targetLanguage)
    } else {
        null
    }
    if (embedded != null) {
        selectAutoDubEmbeddedTrack(embedded)
        return
    }
    // The stream playing now can itself already be a release in the wanted language (its title
    // says so while the track tags say nothing): keep its own audio instead of a second file
    // that could be a different cut.
    val activeStreamIsTargetDub = activeStream?.let { stream ->
        val detected = normalizeLanguageCode(stream.detectedAudioLanguageCode())
        detected != null && detected == normalizeLanguageCode(targetLanguage)
    } == true
    if (activeStreamIsTargetDub && audioTracks.isNotEmpty()) {
        val ownTrack = pickBestEmbeddedAudioTrack(audioTracks)
        if (ownTrack != null) {
            selectAutoDubEmbeddedTrack(ownTrack)
            return
        }
    }
    val videoId = activeVideoId ?: return
    val requestType = contentType ?: parentMetaType
    val playbackKey = activePlaybackKey
    val attemptKey = listOf(
        targetLanguage,
        playbackKey.sourceIdentity,
        playbackKey.videoId.orEmpty(),
        playbackKey.seasonNumber?.toString().orEmpty(),
        playbackKey.episodeNumber?.toString().orEmpty(),
    ).joinToString("|")
    if (autoDubJob?.isActive == true) {
        if (autoDubJobKey == attemptKey) return
        autoDubJob?.cancel()
        autoDubJob = null
    }
    autoDubJobKey = attemptKey
    autoDubSearching = true
    autoDubActiveStreamKey = null
    val memoryKey = autoDubMemoryKey(targetLanguage, requestType, videoId)
    val seasonNumber = activeSeasonNumber
    val episodeNumber = activeEpisodeNumber
    val parentMetaId = parentMetaId
    val verifier = createAudioDubLanguageVerifier()
    autoDubJob = scope.launch {
        try {
            var preferredEntries = runCatching { PlayerTrackPreferenceStorage.loadPreferredDubAddons() }
                .getOrDefault(emptyList())
            var preferredNames = autoDubPreferredAddonNames(preferredEntries, targetLanguage)
            // Joins the source search started when playback began (or one already finished).
            PlayerStreamsRepository.loadSources(
                type = requestType,
                videoId = videoId,
                season = seasonNumber,
                episode = episodeNumber,
                parentMetaId = parentMetaId,
            )
            var applied: AutoDubCandidate? = null
            var appliedIdentity: String? = null
            var pendingIdentity: String? = null
            var pendingRounds = 0
            var loadingWaitRounds = 0
            var settledRounds = 0
            var idleRounds = 0
            while (true) {
                if (activePlaybackKey != playbackKey) return@launch
                if (normalizeLanguageCode(playerSettingsUiState.autoDubLanguage) != targetLanguage) {
                    return@launch
                }
                // Embedded tracks can arrive while the search is running: a dub track in the
                // video's own audio always wins over an external file.
                val embeddedNow = if (audioTracks.isNotEmpty()) {
                    pickEmbeddedDubTrack(audioTracks.filterNot { it.isExternal }, targetLanguage)
                } else {
                    null
                }
                if (embeddedNow != null) {
                    selectAutoDubEmbeddedTrack(embeddedNow)
                    return@launch
                }
                if (activeSourceAudioUrl != null) {
                    // A picked audio source that auto dub did not choose belongs to the viewer.
                    val activeKey = activeAudioSourceStream?.let(::autoDubStreamKey)
                    if (appliedIdentity == null || activeKey != appliedIdentity) return@launch
                }
                val sourceState = PlayerStreamsRepository.sourceState.value
                val loading = sourceState.isAnyLoading || sourceState.groups.any { it.isLoading }
                // Some add-ons may never answer: after the timeout use the streams already found.
                if (loading) loadingWaitRounds++ else loadingWaitRounds = 0
                val sourcesSettled = !loading ||
                    loadingWaitRounds * AutoDubSearchPollMs >= AutoDubSourceLoadingTimeoutMs
                val pick = pickAutoDubCandidate(
                    streams = autoDubReadyStreams(requestType, videoId)
                        .filterNot { stream ->
                            autoDubStreamKey(stream) in autoDubRejectedStreamKeys
                        },
                    targetLanguage = targetLanguage,
                    activeStream = activeStream,
                    rememberedIdentity = AutoDubRememberedPicks[memoryKey],
                    preferredDubAddons = preferredNames,
                )
                val pickIdentity = pick?.stream?.let(::autoDubStreamKey)
                if (pick != null && pickIdentity != null) {
                    if (pendingIdentity == pickIdentity) {
                        pendingRounds++
                    } else {
                        pendingIdentity = pickIdentity
                        pendingRounds = 1
                    }
                } else {
                    pendingIdentity = null
                    pendingRounds = 0
                }
                val appliedStillActive = applied != null &&
                    activeSourceAudioUrl != null &&
                    activeAudioSourceStream?.let(::autoDubStreamKey) == appliedIdentity
                val candidateReady = pick != null && pickIdentity != null && sourcesSettled &&
                    pendingRounds >= AutoDubCandidateSettleRounds
                if (
                    candidateReady &&
                    pick != null &&
                    (applied == null || (appliedStillActive && pick.isMeaningfullyBetterThan(applied)))
                ) {
                    applied = pick
                    appliedIdentity = pickIdentity
                    pendingIdentity = null
                    pendingRounds = 0
                    settledRounds = 0
                    idleRounds = 0
                    autoDubActiveStreamKey = pickIdentity
                    selectPlayerAudioSource(pick.stream, notifyOnApplied = false)
                    val videoIdentity = listOf(
                        playbackKey.sourceIdentity,
                        playbackKey.videoId.orEmpty(),
                        seasonNumber?.toString().orEmpty(),
                        episodeNumber?.toString().orEmpty(),
                    ).joinToString("|")
                    val verification = verifyAutoDubCandidate(
                        stream = pick.stream,
                        identity = pickIdentity,
                        videoIdentity = videoIdentity,
                        targetLanguage = targetLanguage,
                        verifier = verifier,
                        playbackKey = playbackKey,
                    )
                    if (verification == AutoDubVerificationResult.Aborted) return@launch
                    if (verification == AutoDubVerificationResult.Rejected) {
                        autoDubRejectedStreamKeys += pickIdentity
                        val activeKey = activeAudioSourceStream?.let(::autoDubStreamKey)
                        if (activeKey == pickIdentity || (activeSourceAudioUrl != null && activeKey == null)) {
                            clearPlayerAudioSource()
                        }
                        autoDubActiveStreamKey = null
                        applied = null
                        appliedIdentity = null
                        pendingIdentity = null
                        pendingRounds = 0
                        settledRounds = 0
                        idleRounds = 0
                        autoDubSearching = true
                    } else {
                        rememberAutoDubPick(memoryKey, pickIdentity)
                        val updatedEntries = recordPreferredDubAddon(
                            entries = preferredEntries,
                            languageCode = targetLanguage,
                            addonName = pick.stream.addonName,
                        )
                        if (updatedEntries != preferredEntries) {
                            preferredEntries = updatedEntries
                            preferredNames = autoDubPreferredAddonNames(preferredEntries, targetLanguage)
                            runCatching { PlayerTrackPreferenceStorage.savePreferredDubAddons(preferredEntries) }
                        }
                        scope.launch {
                            NuvioToastController.show(
                                getString(Res.string.player_audio_source_auto_selected, pick.stream.streamLabel),
                            )
                        }
                    }
                }
                if (!sourcesSettled) {
                    settledRounds = 0
                    idleRounds = 0
                } else {
                    settledRounds++
                    if (applied == null) idleRounds++
                }
                val appliedActive = applied != null &&
                    activeSourceAudioUrl != null &&
                    activeAudioSourceStream?.let(::autoDubStreamKey) == appliedIdentity
                val betterCandidatePending = applied != null && pendingIdentity != null &&
                    pendingIdentity != appliedIdentity
                autoDubSearching = (loading && !sourcesSettled) ||
                    (applied == null && pick != null) ||
                    (appliedActive && betterCandidatePending)
                // The applied dub and the finished search leave nothing more to watch.
                // While any add-on is still loading, keep scanning new results.
                if (appliedActive && !loading && sourcesSettled && settledRounds >= 3 && !betterCandidatePending) {
                    autoDubSearching = false
                    return@launch
                }
                if (
                    applied == null &&
                    !loading &&
                    sourcesSettled &&
                    settledRounds >= 3 &&
                    idleRounds * AutoDubSearchPollMs >= AutoDubBackgroundSearchRetryMs
                ) {
                    settledRounds = 0
                    idleRounds = 0
                    loadingWaitRounds = 0
                    autoDubSearching = true
                    PlayerStreamsRepository.loadSources(
                        type = requestType,
                        videoId = videoId,
                        season = seasonNumber,
                        episode = episodeNumber,
                        parentMetaId = parentMetaId,
                        forceRefresh = true,
                    )
                }
                delay(AutoDubSearchPollMs)
            }
        } finally {
            if (autoDubJobKey == attemptKey) {
                autoDubJobKey = null
                autoDubSearching = false
            }
        }
    }
}

/**
 * The opened audio source turned out to be in another language than the dub language: blacklist
 * it, go back to the video's own audio and keep searching for the next dub stream.
 */
internal fun PlayerScreenRuntime.rejectAutoDubAudioSource(stream: StreamItem) {
    autoDubRejectedStreamKeys += autoDubStreamKey(stream)
    autoDubActiveStreamKey = null
    autoDubJob?.cancel()
    autoDubJob = null
    autoDubJobKey = null
    clearPlayerAudioSource()
    scope.launch {
        NuvioToastController.show(getString(Res.string.player_audio_source_wrong_language))
    }
    startAutoDubIfNeeded()
}

/** Rejects the external audio source auto dub loaded now, such as a video with music only. */
internal fun PlayerScreenRuntime.rejectActiveAutoDubAudioSource() {
    val stream = activeAudioSourceStream ?: return
    rejectAutoDubAudioSource(stream)
}

private fun autoDubStreamKey(stream: StreamItem): String =
    stream.playerSourceIdentityKey() ?: stream.streamLabel

private enum class AutoDubVerificationResult { Accepted, Rejected, Aborted }

/**
 * Waits for the picked stream to load as the audio source and checks with the speech model that
 * it is really spoken in [targetLanguage]. When the model is not ready yet the stream is kept so
 * playback is not blocked; a detected other or undetermined language rejects the stream.
 */
private suspend fun PlayerScreenRuntime.verifyAutoDubCandidate(
    stream: StreamItem,
    identity: String,
    videoIdentity: String,
    targetLanguage: String,
    verifier: AudioDubLanguageVerifier?,
    playbackKey: PlaybackKey,
): AutoDubVerificationResult {
    if (verifier == null) return AutoDubVerificationResult.Accepted
    var waitedMs = 0L
    while (activeSourceAudioUrl == null && waitedMs < AutoDubSourceLoadingTimeoutMs) {
        if (activePlaybackKey != playbackKey) return AutoDubVerificationResult.Aborted
        val loadedKey = activeAudioSourceStream?.let(::autoDubStreamKey)
        if (loadedKey != null && loadedKey != identity) return AutoDubVerificationResult.Aborted
        delay(200L)
        waitedMs += 200L
    }
    if (activePlaybackKey != playbackKey) return AutoDubVerificationResult.Aborted
    val url = activeSourceAudioUrl ?: return AutoDubVerificationResult.Rejected
    val detected = try {
        verifier.detectLanguage(
            cacheKey = autoDubLanguageCacheKey(videoIdentity, stream),
            url = url,
            headers = activeAudioSourceHeaders,
            durationMs = playbackSnapshot.durationMs,
        )
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        null
    } ?: return AutoDubVerificationResult.Accepted
    return if (audioDubLanguageAccepted(detected, targetLanguage)) {
        AutoDubVerificationResult.Accepted
    } else {
        AutoDubVerificationResult.Rejected
    }
}

private fun PlayerScreenRuntime.selectAutoDubEmbeddedTrack(track: AudioTrack) {
    if (autoDubJob?.isActive == true) {
        autoDubJob?.cancel()
        autoDubJob = null
    }
    autoDubJobKey = null
    autoDubSearching = false
    if (selectedAudioIndex != track.index) {
        isUserExplicitAudioSelection = true
        preferredAudioSelectionApplied = true
        selectedAudioIndex = track.index
        playerController?.selectAudioTrack(track.index)
    }
}
