package com.nuvio.app.features.player

import co.touchlab.kermit.Logger
import com.nuvio.app.features.p2p.P2pSettingsRepository
import com.nuvio.app.features.p2p.P2pStreamRequest
import com.nuvio.app.features.p2p.P2pStreamingEngine
import com.nuvio.app.features.p2p.P2pStreamingState
import com.nuvio.app.features.streams.StreamItem
import com.nuvio.app.features.streams.StreamsRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.coroutineContext
import kotlin.time.TimeMark
import kotlin.time.TimeSource

private val autoDubLog = Logger.withTag("NuvioAutoDub")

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

/** Country flag emojis mapped to the language code they stand for. */
private val AutoDubFlagLanguageCodes: Map<String, String> = mapOf(
    "TR" to "tr", "US" to "en", "GB" to "en", "AU" to "en", "CA" to "en",
    "DE" to "de", "FR" to "fr", "ES" to "es", "IT" to "it", "PT" to "pt", "BR" to "pt",
    "RU" to "ru", "SA" to "ar", "AE" to "ar", "EG" to "ar", "JP" to "ja", "KR" to "ko",
    "CN" to "zh", "TW" to "zh", "IN" to "hi", "PL" to "pl", "NL" to "nl", "SE" to "sv",
    "NO" to "no", "DK" to "da", "FI" to "fi", "GR" to "el", "UA" to "uk", "CZ" to "cs",
    "HU" to "hu", "RO" to "ro", "BG" to "bg", "RS" to "sr", "AZ" to "az", "IR" to "fa",
    "ID" to "id", "TH" to "th", "VN" to "vi", "IL" to "he",
)

private val AutoDubWordPattern = Regex("[\\p{L}\\p{M}\\p{N}]+")

private const val RegionalIndicatorHigh = '\uD83C'
private const val RegionalIndicatorLowFirst = '\uDDE6'
private const val RegionalIndicatorLowLast = '\uDDFF'

/** Turns flag emojis such as "🇹🇷" into their language keyword so the normal word rules see them. */
private fun String.expandAutoDubFlags(): String {
    if (indexOf(RegionalIndicatorHigh) < 0) return this
    val output = StringBuilder(length + 8)
    var index = 0
    while (index < length) {
        val high = this[index]
        if (
            high == RegionalIndicatorHigh &&
            index + 3 < length &&
            this[index + 1] in RegionalIndicatorLowFirst..RegionalIndicatorLowLast &&
            this[index + 2] == RegionalIndicatorHigh &&
            this[index + 3] in RegionalIndicatorLowFirst..RegionalIndicatorLowLast
        ) {
            val first = 'A' + (this[index + 1] - RegionalIndicatorLowFirst)
            val second = 'A' + (this[index + 3] - RegionalIndicatorLowFirst)
            val keyword = AutoDubFlagLanguageCodes["$first$second"]
                ?.let { language -> AutoDubLanguageKeywords[language]?.firstOrNull() }
            if (keyword != null) {
                output.append(' ').append(keyword).append(' ')
                index += 4
                continue
            }
        }
        output.append(high)
        index++
    }
    return output.toString()
}

private val AutoDubLanguageKeywordTokens: Set<String> =
    AutoDubLanguageKeywords.values.flatten().toSet()

/** While the film plays, how long to wait after a finished search before searching again. */
private const val AutoDubBackgroundSearchRetryMs = 20_000L

/** Poll interval of the background dub search. */
private const val AutoDubSearchPollMs = 500L

/** Most time playback waits at start for the dub; the search keeps running afterwards. */
private const val AutoDubStartupGateTimeoutMs = 30_000L

/** How long to wait for every add-on to finish before picking from the streams already listed. */
private const val AutoDubSourceLoadingTimeoutMs = 8_000L

/** How long the best candidate must stay the best before its audio is loaded. */
private const val AutoDubCandidateSettleRounds = 2

/** Most audio candidates auto dub listens to for one film or episode. */
internal const val AutoDubMaxCandidateAttempts = 50

/** Whole preparation budget for one title or episode, including language and sync checks. */
internal const val AutoDubPreparationTimeoutMs = 300_000L

/** Most time spent on the language check of one candidate; sync needs the rest. */
private const val AutoDubLanguageCheckMaxMs = 45_000L

/** How long to wait for embedded tracks and the film duration before judging candidates. */
private const val AutoDubMediaReadyMaxWaitMs = 6_000L

/** Shortest film duration the sync analyzer can compare; the same as the desktop analyzer. */
private const val AutoDubSyncMinDurationMs = 90_000L

/** Time limit for listening to one candidate in the background. */
internal const val AutoDubCandidateTimeoutMs = 30_000L

/** Extra wait for the coroutine timeout around the desktop language verifier. */
private const val AutoDubCandidateTimeoutGraceMs = 5_000L

/** How many recent "language|addon" dub addons are remembered. */
internal const val AutoDubPreferredAddonLimit = 24

private enum class AutoDubWordRole { Audio, Subtitle, None }

private fun String.autoDubTokens(): List<String> =
    AutoDubWordPattern.findAll(expandAutoDubFlags().lowercase()).map { it.value }.toList()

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
    if (autoDubLanguageKeywords(target).any { keyword -> tokens.any { it == keyword } || text.containsWholeWord(keyword) }) {
        return false
    }
    if (target == "tr" && tokens.any { it in AutoDubTurkishDubTokenSet } && !text.hasOtherLanguageThan("tr")) return false
    return AutoDubLanguageKeywords.any { (code, words) ->
        code != target && words.any { word -> tokens.any { it == word } || text.containsWholeWord(word) }
    }
}

/** True when [text] names [targetLanguage] as its audio language. */
private fun autoDubTextMatchesLanguage(text: String, targetLanguage: String): Boolean {
    val languageCode = normalizeLanguageCode(targetLanguage) ?: return false
    val targetKeywords = autoDubLanguageKeywords(languageCode)
    if (targetKeywords.isEmpty()) return false
    val tokens = text.autoDubTokens()
    val targetNamed = tokens.any { it in targetKeywords }
    if (!targetNamed) return false

    val audioCodes = tokens.autoDubAudioLanguageCodes()
    if (audioCodes.any { it != languageCode }) {
        // Another language is clearly the audio language ("Almanca Dublaj", "English Dub"):
        // the target only wins when it is also named as an audio language.
        return languageCode in audioCodes
    }
    // A language named next to a subtitle word only is a subtitle language, not audio.
    val targetRoles = tokens.withIndex()
        .filter { it.value in targetKeywords }
        .map { autoDubWordRole(tokens, it.index) }
    if (targetRoles.isNotEmpty() && targetRoles.none { it != AutoDubWordRole.Subtitle }) return false
    return true
}

// Provider and add-on names describe the provider, not the audio of one stream: they must not
// make every stream of that provider look Turkish or another language.
private fun StreamItem.autoDubTextLowercase(): String =
    listOfNotNull(name, title, description, behaviorHints.filename)
        .joinToString(" ")
        .lowercase()

/**
 * How well [this] stream can be the dub audio source in [targetLanguage]; 0 when it cannot.
 * A subtitle-only release is rejected; a release that names the language as a dub scores higher
 * than one that only names the language.
 */
internal fun StreamItem.autoDubScore(targetLanguage: String): Int {
    // Direct playable URLs are preferred; torrent/P2P streams can also be checked by starting
    // a temporary local stream, but only when the main video is not already using the P2P engine.
    if (!canBeAutoDubCandidateSource()) return 0
    val text = autoDubTextLowercase()
    if (text.isBlank()) return 0
    if (autoDubLanguageKeywords(targetLanguage).isEmpty()) return 0
    val explicitMatch = autoDubTextMatchesLanguage(text, targetLanguage)
    val tokens = text.autoDubTokens()
    val hasDubWord = tokens.indices.any { tokens.isAutoDubDubTokenAt(it) }
    val hasSubtitleWord = tokens.any(::isAutoDubSubtitleToken)
    if (hasSubtitleWord && !hasDubWord) return 0
    // "Dublaj" alone does not prove Turkish; it is still tried after explicitly named sources and
    // accepted only when the audio itself is verified as the wanted language.
    val bareTurkishDub = !explicitMatch && targetLanguage == "tr" && hasDubWord &&
        tokens.any { it in AutoDubTurkishDubTokenSet } &&
        tokens.autoDubAudioLanguageCodes().none { it != "tr" } &&
        !text.hasOtherLanguageThan("tr")
    if (!explicitMatch && !bareTurkishDub) return 0
    if (bareTurkishDub) return 6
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
    return null
}

private fun String.hasOtherLanguageThan(trCode: String): Boolean {
    val tokens = autoDubTokens()
    return AutoDubLanguageKeywords.any { (code, words) ->
        code != trCode && words.any { word -> tokens.any { it == word } || containsWholeWord(word) }
    }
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
    // A language verified from the audio itself by auto dub is stronger evidence than a file or
    // track tag; an unknown file is still never labeled with the wanted language.
    val verifiedAutoDubLanguage = autoDubVerifiedLanguageCode?.let(::usableLanguage)
    return verifiedAutoDubLanguage ?: selectedExternalLanguage ?: activeSourceLanguage ?: anyExternalLanguage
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
        autoDubPreparing = false
        autoDubPreparedAttemptKey = null
        autoDubManualOverrideAttemptKey = null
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
    autoDubManualOverrideAttemptKey = null
    autoDubPreparedAttemptKey = null
    startAutoDubIfNeeded(gatePlayback = false)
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
        val tokens = text.autoDubTokens()
        if (keywords.any { keyword -> text.containsWholeWord(keyword) || tokens.any { it == keyword } }) return true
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

private fun StreamItem.autoDubRankText(): String =
    listOfNotNull(name, title, description, behaviorHints.filename)
        .joinToString(" ")

private fun StreamItem.toAutoDubCandidate(
    score: Int,
    activeResolution: Int,
    rememberedIdentity: String?,
    preferredDubAddons: List<String>,
): AutoDubCandidate {
    val resolution = autoDubStreamQualityRank(autoDubRankText())
    return AutoDubCandidate(
        stream = this,
        score = score,
        resolutionMatch = activeResolution > 0 && resolution == activeResolution,
        resolution = resolution,
        videoSize = behaviorHints.videoSize ?: 0L,
        remembered = rememberedIdentity != null && playerSourceIdentityKey() == rememberedIdentity,
        preferredAddonRank = autoDubPreferredAddonRank(addonName, preferredDubAddons),
    )
}

/**
 * True when the stream names no language and no dub marker, so it can only be checked by
 * listening to it (for example "Film 1080p" from Dizipod or PowerSinema).
 */
internal fun StreamItem.isAutoDubUnlabeledCandidate(): Boolean {
    if (!canBeAutoDubCandidateSource()) return false
    val text = autoDubTextLowercase()
    if (text.isBlank()) return false
    if (detectedAudioLanguageCode() != null) return false
    val tokens = text.autoDubTokens()
    if (tokens.any(::isAutoDubLanguageToken)) return false
    if (tokens.any { it in AutoDubTurkishDubTokenSet }) return false
    val hasDubWord = tokens.indices.any { tokens.isAutoDubDubTokenAt(it) }
    val hasSubtitleWord = tokens.any(::isAutoDubSubtitleToken)
    if (hasSubtitleWord && !hasDubWord) return false
    return true
}

private fun StreamItem.canBeAutoDubCandidateSource(): Boolean =
    canBePlayerAudioSource() && (playableDirectUrl != null || canStreamAsP2pAudio())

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
    val activeResolution = activeStream?.autoDubRankText()?.let(::autoDubStreamQualityRank) ?: 0
    return streams
        .asSequence()
        .filter { stream ->
            val key = stream.playerSourceIdentityKey()
            (key == null || key != activeKey) && stream.playableDirectUrl != activeUrl
        }
        .mapNotNull { stream ->
            val score = stream.autoDubScore(targetLanguage)
            if (score <= 0) return@mapNotNull null
            stream.toAutoDubCandidate(
                score = score,
                activeResolution = activeResolution,
                rememberedIdentity = rememberedIdentity,
                preferredDubAddons = preferredDubAddons,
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

/**
 * Candidates auto dub listens to one by one: streams that name the target language first, then
 * streams with no language in their name, then every other playable stream (titles can lie about
 * language, so even a differently named release is checked by the speech model before it can be
 * applied). Direct files come before torrent/P2P candidates because they can be checked without
 * starting the P2P engine. The list is capped by [limit].
 */
internal fun pickAutoDubTestCandidates(
    streams: List<StreamItem>,
    targetLanguage: String,
    activeStream: StreamItem?,
    rememberedIdentity: String? = null,
    preferredDubAddons: List<String> = emptyList(),
    excludedKeys: Set<String> = emptySet(),
    limit: Int = AutoDubMaxCandidateAttempts,
): List<AutoDubCandidate> {
    if (limit <= 0) return emptyList()
    val activeKey = activeStream?.playerSourceIdentityKey()
    val activeUrl = activeStream?.playableDirectUrl
    val activeResolution = activeStream?.autoDubRankText()?.let(::autoDubStreamQualityRank) ?: 0
    val comparable = streams
        .asSequence()
        .filter { stream -> stream.canBeAutoDubCandidateSource() }
        .filter { stream ->
            val key = stream.playerSourceIdentityKey()
            (key == null || key != activeKey) && (activeUrl == null || stream.playableDirectUrl != activeUrl)
        }
        .filter { stream -> (stream.playerSourceIdentityKey() ?: stream.streamLabel) !in excludedKeys }
        .distinctBy { stream -> stream.playerSourceIdentityKey() ?: stream.streamLabel }
        .toList()
    val order = Comparator<AutoDubCandidate> { a, b ->
        val aDirect = a.stream.playableDirectUrl != null
        val bDirect = b.stream.playableDirectUrl != null
        if (aDirect != bDirect) return@Comparator if (aDirect) -1 else 1
        val byQuality = compareAutoDubCandidates(a, b)
        if (byQuality != 0) byQuality else b.videoSize.compareTo(a.videoSize)
    }
    val named = comparable
        .mapNotNull { stream ->
            val score = stream.autoDubScore(targetLanguage)
            if (score <= 0) return@mapNotNull null
            stream.toAutoDubCandidate(
                score = score,
                activeResolution = activeResolution,
                rememberedIdentity = rememberedIdentity,
                preferredDubAddons = preferredDubAddons,
            )
        }
        .sortedWith(order)
    val namedKeys = named.mapTo(mutableSetOf()) { it.stream.playerSourceIdentityKey() ?: it.stream.streamLabel }
    val unlabeled = comparable
        .filter { stream -> (stream.playerSourceIdentityKey() ?: stream.streamLabel) !in namedKeys }
        .filter { stream -> stream.isAutoDubUnlabeledCandidate() }
        .map { stream ->
            stream.toAutoDubCandidate(
                score = 0,
                activeResolution = activeResolution,
                rememberedIdentity = rememberedIdentity,
                preferredDubAddons = preferredDubAddons,
            )
        }
        .sortedWith(order)
    val prioritizedKeys = namedKeys + unlabeled.map { it.stream.playerSourceIdentityKey() ?: it.stream.streamLabel }
    val otherLabeled = comparable
        .filter { stream -> (stream.playerSourceIdentityKey() ?: stream.streamLabel) !in prioritizedKeys }
        .map { stream ->
            stream.toAutoDubCandidate(
                score = 0,
                activeResolution = activeResolution,
                rememberedIdentity = rememberedIdentity,
                preferredDubAddons = preferredDubAddons,
            )
        }
        .sortedWith(order)
    return (named + unlabeled + otherLabeled).take(limit)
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
 * Starts the shared source search as soon as playback begins when auto dub is on. Playback waits
 * behind the preparation overlay until a remembered, embedded or verified external source is
 * ready, or the 30 second budget runs out.
 */
internal fun PlayerScreenRuntime.prepareAutoDubSourceSearchIfNeeded() {
    val targetLanguage = normalizeLanguageCode(playerSettingsUiState.autoDubLanguage)
    if (
        targetLanguage == null ||
        targetLanguage == AudioLanguageOption.DEFAULT ||
        targetLanguage == AudioLanguageOption.DEVICE ||
        targetLanguage == AudioLanguageOption.ORIGINAL ||
        activeSourceAudioUrl != null
    ) {
        autoDubPreparing = false
        return
    }
    val attemptKey = autoDubAttemptKey(targetLanguage, activePlaybackKey)
    if (autoDubManualOverrideAttemptKey == attemptKey) {
        autoDubPreparing = false
        return
    }
    if (autoDubJob?.isActive == true) {
        if (autoDubJobKey == attemptKey) return
        autoDubJob?.cancel()
        autoDubJob = null
        autoDubJobKey = null
    }
    ensureAutoDubLanguageModel()
    startAutoDubIfNeeded(gatePlayback = true)
}

/** Stops auto dub for this attempt after the viewer picked an audio source by hand. */
internal fun PlayerScreenRuntime.onManualAudioSourceSelected() {
    val targetLanguage = normalizeLanguageCode(playerSettingsUiState.autoDubLanguage)
    val attemptKey = targetLanguage?.let { autoDubAttemptKey(it, activePlaybackKey) }
    autoDubJob?.cancel()
    autoDubJob = null
    autoDubJobKey = null
    autoDubSearching = false
    autoDubPreparing = false
    autoDubActiveStreamKey = null
    if (attemptKey != null) {
        autoDubStartupGateReleasedAttemptKey = attemptKey
        autoDubManualOverrideAttemptKey = attemptKey
    }
}

private fun PlayerScreenRuntime.autoDubAttemptKey(
    targetLanguage: String,
    playbackKey: PlaybackKey,
): String = listOf(
    targetLanguage,
    playbackKey.sourceIdentity,
    playbackKey.videoId.orEmpty(),
    playbackKey.seasonNumber?.toString().orEmpty(),
    playbackKey.episodeNumber?.toString().orEmpty(),
).joinToString("|")

private fun PlayerScreenRuntime.autoDubPreparationRemainingMs(start: TimeMark): Long =
    (AutoDubPreparationTimeoutMs - start.elapsedNow().inWholeMilliseconds).coerceAtLeast(0L)

private fun PlayerScreenRuntime.clearAutoDubStoredSource(targetLanguage: String) {
    val videoId = activeVideoId ?: return
    val requestType = contentType ?: parentMetaType
    val memoryKey = autoDubMemoryKey(targetLanguage, requestType, videoId)
    runCatching { PlayerTrackPreferenceStorage.saveAutoDubSource(memoryKey, null) }
}

private fun PlayerScreenRuntime.applyPreparedAutoDubSource(
    stream: StreamItem,
    delayMs: Int,
    targetLanguage: String,
    attemptKey: String,
    memoryKey: String,
) {
    val identity = autoDubStreamKey(stream)
    autoDubActiveStreamKey = identity
    autoDubVerifiedLanguageCode = normalizeLanguageCode(targetLanguage)
    selectPlayerAudioSource(stream, notifyOnApplied = false)
    if (delayMs != 0) applyAutoSyncedAudioDelay(delayMs)
    rememberAutoDubPick(memoryKey, identity)
    autoDubPreparedAttemptKey = attemptKey
    autoDubPreparing = false
    autoDubStartupGateReleasedAttemptKey = attemptKey
    autoDubSearching = false
    autoDubLog.i { "applied source=${stream.streamLabel} delayMs=$delayMs" }
}

/**
 * Called from [refreshTracks] and when playback starts. It first loads the dub source remembered
 * for this title or episode; otherwise it checks the video's own tracks for an embedded dub, then
 * listens to external candidates in the background and accepts one only after both its language
 * and its audio-video alignment are verified. No source is accepted after the preparation time
 * limit; the viewer then continues with the video's own audio and Turkish subtitles.
 */
internal fun PlayerScreenRuntime.startAutoDubIfNeeded(gatePlayback: Boolean = true) {
    if (!hasCoroutineScope()) return
    val targetLanguage = normalizeLanguageCode(playerSettingsUiState.autoDubLanguage) ?: run {
        autoDubPreparing = false
        return
    }
    if (
        targetLanguage == AudioLanguageOption.DEFAULT ||
        targetLanguage == AudioLanguageOption.DEVICE ||
        targetLanguage == AudioLanguageOption.ORIGINAL
    ) {
        autoDubPreparing = false
        return
    }
    if (activeSourceAudioUrl != null) {
        autoDubPreparing = false
        return
    }
    val videoId = activeVideoId ?: run {
        autoDubPreparing = false
        return
    }
    val requestType = contentType ?: parentMetaType
    val playbackKey = activePlaybackKey
    val attemptKey = autoDubAttemptKey(targetLanguage, playbackKey)
    if (autoDubManualOverrideAttemptKey == attemptKey) {
        autoDubPreparing = false
        return
    }

    // The video's own tracks may arrive in more than one scan; the dub pick is cheap and stays
    // checked, so a late dub track still wins over the first partial list.
    val embedded = if (audioTracks.isNotEmpty()) {
        pickEmbeddedDubTrack(audioTracks.filterNot { it.isExternal }, targetLanguage)
    } else {
        null
    }
    if (embedded != null) {
        selectAutoDubEmbeddedTrack(embedded, attemptKey)
        return
    }
    if (autoDubPreparedAttemptKey == attemptKey) {
        autoDubPreparing = false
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
            selectAutoDubEmbeddedTrack(ownTrack, attemptKey)
            return
        }
    }
    if (autoDubJob?.isActive == true) {
        if (autoDubJobKey == attemptKey) return
        autoDubJob?.cancel()
        autoDubJob = null
    }
    val shouldHoldPlayback = gatePlayback && autoDubStartupGateReleasedAttemptKey != attemptKey
    autoDubLog.i {
        "start lang=$targetLanguage hold=$shouldHoldPlayback source=${activeStream?.streamLabel.orEmpty()}"
    }
    autoDubJobKey = attemptKey
    // Scan silently in the background; do not show searching/applying UI while the user watches.
    autoDubSearching = false
    autoDubActiveStreamKey = null
    autoDubPreparing = shouldHoldPlayback
    val memoryKey = autoDubMemoryKey(targetLanguage, requestType, videoId)
    val seasonNumber = activeSeasonNumber
    val episodeNumber = activeEpisodeNumber
    val parentMetaId = parentMetaId
    val verifier = createAudioDubLanguageVerifier()
    val launchedJob = scope.launch {
        try {
            val preparationStart = TimeSource.Monotonic.markNow()
            if (shouldHoldPlayback) {
                // Never keep the film waiting longer than the startup budget; the search goes on.
                scope.launch {
                    delay(AutoDubStartupGateTimeoutMs)
                    if (
                        autoDubJobKey == attemptKey &&
                        activePlaybackKey == playbackKey &&
                        autoDubPreparing
                    ) {
                        autoDubPreparing = false
                        autoDubStartupGateReleasedAttemptKey = attemptKey
                    }
                }
            }
            var preferredEntries = runCatching { PlayerTrackPreferenceStorage.loadPreferredDubAddons() }
                .getOrDefault(emptyList())
            var preferredNames = autoDubPreferredAddonNames(preferredEntries, targetLanguage)

            // A dub source found and verified before opens at once, without a new search.
            val stored = runCatching { PlayerTrackPreferenceStorage.loadAutoDubSource(memoryKey) }.getOrNull()
            if (stored != null) {
                val storedStream = stored.toStreamItem()
                val storedKey = autoDubStreamKey(storedStream)
                if (storedKey in autoDubRejectedStreamKeys) {
                    runCatching { PlayerTrackPreferenceStorage.saveAutoDubSource(memoryKey, null) }
                } else {
                    applyPreparedAutoDubSource(
                        stream = storedStream,
                        delayMs = stored.delayMs,
                        targetLanguage = targetLanguage,
                        attemptKey = attemptKey,
                        memoryKey = memoryKey,
                    )
                    return@launch
                }
            }

            // Joins the source search started when playback began (or one already finished).
            PlayerStreamsRepository.loadSources(
                type = requestType,
                videoId = videoId,
                season = seasonNumber,
                episode = episodeNumber,
                parentMetaId = parentMetaId,
            )
            var loadingWaitRounds = 0
            var settledRounds = 0
            var mediaWaitRounds = 0
            while (true) {
                if (activePlaybackKey != playbackKey) return@launch
                if (normalizeLanguageCode(playerSettingsUiState.autoDubLanguage) != targetLanguage) {
                    return@launch
                }
                val embeddedNow = if (audioTracks.isNotEmpty()) {
                    pickEmbeddedDubTrack(audioTracks.filterNot { it.isExternal }, targetLanguage)
                } else {
                    null
                }
                if (embeddedNow != null) {
                    selectAutoDubEmbeddedTrack(embeddedNow, attemptKey)
                    return@launch
                }
                if (activeSourceAudioUrl != null) {
                    // Auto dub has not switched the audio itself; this source belongs to the viewer.
                    return@launch
                }
                if (autoDubPreparationRemainingMs(preparationStart) <= 0L) {
                    finishAutoDubPreparationWithoutDub(memoryKey, attemptKey)
                    return@launch
                }
                val sourceState = PlayerStreamsRepository.sourceState.value
                val loading = sourceState.isAnyLoading || sourceState.groups.any { it.isLoading }
                // Some add-ons may never answer: after the timeout use the streams already found.
                if (loading) loadingWaitRounds++ else loadingWaitRounds = 0
                val sourcesSettled = !loading ||
                    loadingWaitRounds * AutoDubSearchPollMs >= AutoDubSourceLoadingTimeoutMs
                if (!sourcesSettled) {
                    settledRounds = 0
                    delay(AutoDubSearchPollMs)
                    continue
                }
                settledRounds++
                if (settledRounds < AutoDubCandidateSettleRounds) {
                    delay(AutoDubSearchPollMs)
                    continue
                }
                // Embedded tracks and the film duration must be read before an external candidate
                // can be judged; wait a little for them, but never past the preparation limit.
                val tracksChecked = audioTracks.isNotEmpty() ||
                    (playerController != null && playbackSnapshotKey == playbackKey && !playbackSnapshot.isLoading)
                val durationReady = playbackSnapshot.durationMs > 0L
                if (!(tracksChecked && durationReady) &&
                    mediaWaitRounds * AutoDubSearchPollMs < AutoDubMediaReadyMaxWaitMs
                ) {
                    mediaWaitRounds++
                    delay(AutoDubSearchPollMs)
                    continue
                }
                if (playbackSnapshot.durationMs < AutoDubSyncMinDurationMs) {
                    // Without the film duration the sound cannot be verified against the picture.
                    finishAutoDubPreparationWithoutDub(memoryKey, attemptKey)
                    return@launch
                }
                val triedKeys = autoDubTriedStreamKeysByItem.getOrPut(memoryKey) { mutableSetOf() }
                val remaining = (AutoDubMaxCandidateAttempts - triedKeys.size).coerceAtLeast(0)
                if (remaining == 0) {
                    finishAutoDubPreparationWithoutDub(memoryKey, attemptKey)
                    return@launch
                }
                val excluded = autoDubRejectedStreamKeys + triedKeys
                val candidates = pickAutoDubTestCandidates(
                    streams = autoDubReadyStreams(requestType, videoId),
                    targetLanguage = targetLanguage,
                    activeStream = activeStream,
                    rememberedIdentity = AutoDubRememberedPicks[memoryKey],
                    preferredDubAddons = preferredNames,
                    excludedKeys = excluded,
                    limit = remaining,
                )
                autoDubLog.i {
                    "candidates=${candidates.size} tried=${triedKeys.size} " +
                        "first=${candidates.firstOrNull()?.stream?.streamLabel.orEmpty()}"
                }
                if (candidates.isEmpty()) {
                    finishAutoDubPreparationWithoutDub(memoryKey, attemptKey)
                    return@launch
                }
                val videoIdentity = listOf(
                    playbackKey.sourceIdentity,
                    playbackKey.videoId.orEmpty(),
                    seasonNumber?.toString().orEmpty(),
                    episodeNumber?.toString().orEmpty(),
                ).joinToString("|")
                var modelUnavailable = false
                for (candidate in candidates) {
                    if (activePlaybackKey != playbackKey) return@launch
                    if (normalizeLanguageCode(playerSettingsUiState.autoDubLanguage) != targetLanguage) {
                        return@launch
                    }
                    val embeddedDuring = if (audioTracks.isNotEmpty()) {
                        pickEmbeddedDubTrack(audioTracks.filterNot { it.isExternal }, targetLanguage)
                    } else {
                        null
                    }
                    if (embeddedDuring != null) {
                        selectAutoDubEmbeddedTrack(embeddedDuring, attemptKey)
                        return@launch
                    }
                    if (activeSourceAudioUrl != null) return@launch
                    val identity = autoDubStreamKey(candidate.stream)
                    if (identity in triedKeys || identity in autoDubRejectedStreamKeys) continue
                    if (triedKeys.size >= AutoDubMaxCandidateAttempts) break
                    val verification = verifyAutoDubCandidateSilently(
                        candidate = candidate,
                        videoIdentity = videoIdentity,
                        targetLanguage = targetLanguage,
                        verifier = verifier,
                        playbackKey = playbackKey,
                        preparationStart = preparationStart,
                    )
                    when (verification) {
                        AutoDubVerificationResult.Aborted -> return@launch
                        AutoDubVerificationResult.ModelUnavailable -> {
                            autoDubLog.i { "model not ready; waiting" }
                            modelUnavailable = true
                            break
                        }
                        AutoDubVerificationResult.Inconclusive -> {
                            // This one file had no clear speech; keep checking the remaining candidates.
                            autoDubLog.i { "inconclusive id=$identity" }
                            triedKeys += identity
                        }
                        AutoDubVerificationResult.Rejected -> {
                            autoDubLog.i { "rejected id=$identity" }
                            triedKeys += identity
                            autoDubRejectedStreamKeys += identity
                        }
                        is AutoDubVerificationResult.Accepted -> {
                            autoDubLog.i { "accepted id=$identity delayMs=${verification.delayMs}" }
                            triedKeys += identity
                            val delayMs = verification.delayMs
                            val persisted = candidate.stream.toPersistedAutoDubSource(delayMs)
                            if (persisted != null) {
                                runCatching {
                                    PlayerTrackPreferenceStorage.saveAutoDubSource(memoryKey, persisted)
                                }
                            }
                            applyPreparedAutoDubSource(
                                stream = candidate.stream,
                                delayMs = delayMs,
                                targetLanguage = targetLanguage,
                                attemptKey = attemptKey,
                                memoryKey = memoryKey,
                            )
                            val updatedEntries = recordPreferredDubAddon(
                                entries = preferredEntries,
                                languageCode = targetLanguage,
                                addonName = candidate.stream.addonName,
                            )
                            if (updatedEntries != preferredEntries) {
                                preferredEntries = updatedEntries
                                preferredNames = autoDubPreferredAddonNames(preferredEntries, targetLanguage)
                                runCatching {
                                    PlayerTrackPreferenceStorage.savePreferredDubAddons(preferredEntries)
                                }
                            }
                            return@launch
                        }
                    }
                }
                if (modelUnavailable) {
                    // The speech model is still downloading; keep the overlay up within the limit.
                    if (autoDubPreparationRemainingMs(preparationStart) <= 0L) {
                        finishAutoDubPreparationWithoutDub(memoryKey, attemptKey)
                        return@launch
                    }
                    delay(1_000L)
                    continue
                }
                finishAutoDubPreparationWithoutDub(memoryKey, attemptKey)
                return@launch
            }
        } finally {
            if (autoDubJob === coroutineContext[Job]) {
                autoDubJobKey = null
                autoDubSearching = false
                autoDubPreparing = false
                autoDubJob = null
                if (autoDubStartupGateReleasedAttemptKey != attemptKey) {
                    autoDubStartupGateReleasedAttemptKey = attemptKey
                }
            }
        }
    }
    autoDubJob = launchedJob
}

private suspend fun PlayerScreenRuntime.finishAutoDubPreparationWithoutDub(
    memoryKey: String,
    attemptKey: String,
) {
    autoDubPreparedAttemptKey = attemptKey
    autoDubPreparing = false
    autoDubStartupGateReleasedAttemptKey = attemptKey
    autoDubSearching = false
    autoDubLog.i { "no dub verified; keep own audio attempt=$attemptKey" }
    enableTurkishSubtitleFallbackIfNeeded()
    val playbackKey = activePlaybackKey
    // The film keeps playing. Look again after a while: slow add-ons, the model download and
    // temporarily failing sources must not stop auto dub from finding the right audio later.
    if (!hasCoroutineScope()) return
    scope.launch {
        delay(AutoDubBackgroundSearchRetryMs)
        if (activePlaybackKey != playbackKey) return@launch
        if (activeSourceAudioUrl != null) return@launch
        if (normalizeLanguageCode(playerSettingsUiState.autoDubLanguage) == null) return@launch
        if (autoDubJob?.isActive == true) return@launch
        if (autoDubPreparedAttemptKey == attemptKey) {
            autoDubPreparedAttemptKey = null
            startAutoDubIfNeeded(gatePlayback = false)
        }
    }
}

/**
 * Picks a Turkish subtitle for the film while it plays with its own audio. Built-in tracks come
 * first, then add-on subtitles; it waits a short while for the track lists to arrive.
 */
internal fun PlayerScreenRuntime.enableTurkishSubtitleFallbackIfNeeded() {
    if (!hasCoroutineScope()) return
    val playbackKey = activePlaybackKey
    scope.launch {
        repeat(12) {
            if (activePlaybackKey != playbackKey) return@launch
            val activeAddon = selectedAddonSubtitle
            val currentBuiltIn = availableSubtitleTracks.firstOrNull { it.index == activeSubtitleIndex }
            val alreadyTurkish = (useCustomSubtitles && activeAddon != null &&
                addonSubtitleMatchesLanguage(activeAddon, "tr")) ||
                (!useCustomSubtitles && currentBuiltIn != null &&
                    subtitleTrackMatchesLanguage(currentBuiltIn, "tr"))
            if (alreadyTurkish) return@launch
            val builtIn = availableSubtitleTracks.firstOrNull { track ->
                track.index >= 0 && subtitleTrackMatchesLanguage(track, "tr")
            }
            if (builtIn != null) {
                selectBuiltInSubtitleByUser(builtIn.index)
                return@launch
            }
            val addon = visibleAddonSubtitles.firstOrNull { subtitle ->
                addonSubtitleMatchesLanguage(subtitle, "tr")
            }
            if (addon != null) {
                selectAddonSubtitleByUser(addon)
                return@launch
            }
            delay(500L)
        }
    }
}

/**
 * The loaded dub audio failed during playback: drop it, forget the remembered source and keep
 * looking for the next verified source while the video continues with its own audio.
 */
internal fun PlayerScreenRuntime.tryAutoDubFallbackAfterAudioFailure(): Boolean {
    val active = activeAudioSourceStream ?: return false
    val activeDubKey = autoDubActiveStreamKey ?: return false
    if (activeSourceAudioUrl == null) return false
    val targetLanguage = normalizeLanguageCode(playerSettingsUiState.autoDubLanguage) ?: return false
    if (
        targetLanguage == AudioLanguageOption.DEFAULT ||
        targetLanguage == AudioLanguageOption.DEVICE ||
        targetLanguage == AudioLanguageOption.ORIGINAL
    ) return false
    autoDubRejectedStreamKeys += activeDubKey
    autoDubRejectedStreamKeys += autoDubStreamKey(active)
    autoDubLog.w { "audio source failed; fallback source=${active.streamLabel}" }
    clearAutoDubStoredSource(targetLanguage)
    val videoId = activeVideoId
    if (videoId != null) {
        val memoryKey = autoDubMemoryKey(targetLanguage, contentType ?: parentMetaType, videoId)
        autoDubNotFoundNotifiedKeys.remove(memoryKey)
    }
    autoDubActiveStreamKey = null
    autoDubPreparedAttemptKey = null
    autoDubJob?.cancel()
    autoDubJob = null
    autoDubJobKey = null
    autoDubPreparing = false
    autoDubStartupGateReleasedAttemptKey = autoDubAttemptKey(targetLanguage, activePlaybackKey)
    clearPlayerAudioSource()
    errorMessage = null
    startAutoDubIfNeeded(gatePlayback = false)
    return true
}

/**
 * The opened audio source turned out to be in another language than the dub language: blacklist
 * it, forget the remembered source, go back to the video's own audio and try the next dub.
 */
internal fun PlayerScreenRuntime.rejectAutoDubAudioSource(stream: StreamItem) {
    autoDubLog.w { "rejected loaded audio source=${stream.streamLabel}" }
    autoDubRejectedStreamKeys += autoDubStreamKey(stream)
    normalizeLanguageCode(playerSettingsUiState.autoDubLanguage)?.let { language ->
        clearAutoDubStoredSource(language)
        autoDubStartupGateReleasedAttemptKey = autoDubAttemptKey(language, activePlaybackKey)
    }
    autoDubActiveStreamKey = null
    autoDubPreparedAttemptKey = null
    autoDubJob?.cancel()
    autoDubJob = null
    autoDubJobKey = null
    autoDubPreparing = false
    clearPlayerAudioSource()
    startAutoDubIfNeeded(gatePlayback = true)
}

/** Rejects the external audio source auto dub loaded now, such as a video with music only. */
internal fun PlayerScreenRuntime.rejectActiveAutoDubAudioSource() {
    val stream = activeAudioSourceStream ?: return
    rejectAutoDubAudioSource(stream)
}

private fun autoDubStreamKey(stream: StreamItem): String =
    stream.playerSourceIdentityKey() ?: stream.streamLabel

private sealed interface AutoDubVerificationResult {
    data class Accepted(val delayMs: Int) : AutoDubVerificationResult
    data object Rejected : AutoDubVerificationResult
    data object Aborted : AutoDubVerificationResult
    data object ModelUnavailable : AutoDubVerificationResult
    data object Inconclusive : AutoDubVerificationResult
}

private data class AutoDubDetection(val language: String?)

/**
 * Listens to the candidate's own file in the background and checks with the speech model that it
 * is really spoken in [targetLanguage]. Direct URLs are checked as-is; torrent/P2P candidates are
 * opened through a temporary local P2P stream only when the main video is not using the P2P engine.
 * A candidate is accepted only when the language is verified and the audio lines up with the video.
 */
private suspend fun PlayerScreenRuntime.verifyAutoDubCandidateSilently(
    candidate: AutoDubCandidate,
    videoIdentity: String,
    targetLanguage: String,
    verifier: AudioDubLanguageVerifier?,
    playbackKey: PlaybackKey,
    preparationStart: TimeMark,
): AutoDubVerificationResult {
    if (activePlaybackKey != playbackKey) return AutoDubVerificationResult.Aborted
    val stream = candidate.stream
    var p2pStartedForCheck = false
    try {
        val resolved = resolveAutoDubCandidateUrl(stream, preparationStart)
        p2pStartedForCheck = resolved.startedP2p
        val url = resolved.url ?: return resolved.failure
        val headers = resolved.headers

        // Without a speech verifier we cannot be sure about the language; never auto-apply a dub.
        if (verifier == null) return AutoDubVerificationResult.ModelUnavailable

        val remainingForLanguage = minOf(
            AutoDubLanguageCheckMaxMs,
            autoDubPreparationRemainingMs(preparationStart),
        )
        if (remainingForLanguage <= 0L) return AutoDubVerificationResult.Rejected
        val completed = try {
            withTimeoutOrNull(remainingForLanguage + AutoDubCandidateTimeoutGraceMs) {
                AutoDubDetection(
                    verifier.detectLanguage(
                        cacheKey = autoDubLanguageCacheKey(videoIdentity, stream),
                        url = url,
                        headers = headers,
                        durationMs = playbackSnapshot.durationMs,
                        timeoutMs = remainingForLanguage,
                    ),
                )
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            return AutoDubVerificationResult.Inconclusive
        } ?: return AutoDubVerificationResult.Inconclusive
        if (activePlaybackKey != playbackKey) return AutoDubVerificationResult.Aborted
        if (normalizeLanguageCode(playerSettingsUiState.autoDubLanguage) != targetLanguage) {
            return AutoDubVerificationResult.Aborted
        }
        if (activeSourceAudioUrl != null) return AutoDubVerificationResult.Aborted
        val detected = completed.language
        autoDubLog.i {
            "lang source=${stream.streamLabel} detected=$detected target=$targetLanguage"
        }
        if (detected == null) {
            // Do not guess the language from titles. Unverified audio must not be auto-applied.
            return AutoDubVerificationResult.Inconclusive
        } else if (!audioDubLanguageAccepted(detected, targetLanguage)) {
            return AutoDubVerificationResult.Rejected
        }

        val analyzer = createAudioSourceSyncAnalyzer() ?: return AutoDubVerificationResult.Rejected
        val remainingForSync = autoDubPreparationRemainingMs(preparationStart)
        if (remainingForSync <= 0L) return AutoDubVerificationResult.Rejected
        val isP2p = activeTorrentInfoHash != null
        val referenceUrl = if (isP2p) {
            p2pResolvedSourceUrl ?: return AutoDubVerificationResult.Rejected
        } else {
            activeSourceUrl
        }
        val referenceHeaders = if (isP2p) emptyMap() else activeSourceHeaders
        fun usableLanguage(raw: String?): String? =
            raw?.trim()?.takeIf {
                it.isNotBlank() &&
                    !it.equals("und", ignoreCase = true) &&
                    !it.equals("unknown", ignoreCase = true)
            }
        val referenceLanguage = usableLanguage(
            audioTracks.firstOrNull { it.isSelected && !it.isExternal }?.language
                ?: audioTracks.firstOrNull { !it.isExternal }?.language,
        )
        val syncOutcome = try {
            withTimeoutOrNull(remainingForSync + AutoDubCandidateTimeoutGraceMs) {
                analyzer.analyzeAlignment(
                    referenceUrl = referenceUrl,
                    referenceHeaders = referenceHeaders,
                    targetUrl = url,
                    targetHeaders = headers,
                    durationMs = playbackSnapshot.durationMs,
                    referenceLanguage = referenceLanguage,
                    targetLanguage = targetLanguage,
                    timeoutMs = remainingForSync,
                )
            } ?: AudioSourceSyncOutcome.Unreliable
        } catch (timeout: TimeoutCancellationException) {
            AudioSourceSyncOutcome.Unreliable
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            AudioSourceSyncOutcome.Unreliable
        }
        if (activePlaybackKey != playbackKey) return AutoDubVerificationResult.Aborted
        if (normalizeLanguageCode(playerSettingsUiState.autoDubLanguage) != targetLanguage) {
            return AutoDubVerificationResult.Aborted
        }
        if (activeSourceAudioUrl != null) return AutoDubVerificationResult.Aborted
        autoDubLog.i { "sync source=${stream.streamLabel} outcome=$syncOutcome" }
        return when (syncOutcome) {
            is AudioSourceSyncOutcome.Matched -> AutoDubVerificationResult.Accepted(syncOutcome.delayMs)
            AudioSourceSyncOutcome.Unreliable -> AutoDubVerificationResult.Rejected
        }
    } finally {
        if (p2pStartedForCheck) {
            runCatching { P2pStreamingEngine.stopStream() }
        }
    }
}

private data class AutoDubResolvedCandidate(
    val url: String?,
    val headers: Map<String, String>,
    val startedP2p: Boolean,
    val failure: AutoDubVerificationResult,
)

private suspend fun PlayerScreenRuntime.resolveAutoDubCandidateUrl(
    stream: StreamItem,
    preparationStart: TimeMark,
): AutoDubResolvedCandidate {
    stream.playableDirectUrl?.let { direct ->
        return AutoDubResolvedCandidate(
            url = direct,
            headers = sanitizePlaybackHeaders(stream.behaviorHints.proxyHeaders?.request),
            startedP2p = false,
            failure = AutoDubVerificationResult.Rejected,
        )
    }
    if (!stream.canStreamAsP2pAudio()) {
        return AutoDubResolvedCandidate(null, emptyMap(), false, AutoDubVerificationResult.Rejected)
    }
    if (activeTorrentInfoHash != null || audioSourceP2pInfoHash != null) {
        return AutoDubResolvedCandidate(null, emptyMap(), false, AutoDubVerificationResult.Rejected)
    }
    val remaining = autoDubPreparationRemainingMs(preparationStart)
    if (remaining <= 0L) {
        return AutoDubResolvedCandidate(null, emptyMap(), false, AutoDubVerificationResult.Rejected)
    }
    val infoHash = stream.p2pInfoHash
        ?: return AutoDubResolvedCandidate(null, emptyMap(), false, AutoDubVerificationResult.Rejected)
    return try {
        val localUrl = withTimeoutOrNull(remaining) {
            P2pStreamingEngine.startStream(
                P2pStreamRequest(
                    infoHash = infoHash,
                    fileIdx = stream.p2pFileIdx,
                    filename = stream.behaviorHints.filename,
                    trackers = stream.p2pTrackers,
                ),
            )
        } ?: return AutoDubResolvedCandidate(null, emptyMap(), false, AutoDubVerificationResult.Rejected)
        AutoDubResolvedCandidate(
            url = localUrl,
            headers = emptyMap(),
            startedP2p = true,
            failure = AutoDubVerificationResult.Rejected,
        )
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        AutoDubResolvedCandidate(null, emptyMap(), false, AutoDubVerificationResult.Rejected)
    }
}

private fun PlayerScreenRuntime.selectAutoDubEmbeddedTrack(
    track: AudioTrack,
    attemptKey: String,
) {
    if (autoDubJob?.isActive == true) {
        autoDubJob?.cancel()
        autoDubJob = null
    }
    autoDubJobKey = null
    autoDubSearching = false
    autoDubPreparing = false
    autoDubStartupGateReleasedAttemptKey = attemptKey
    autoDubPreparedAttemptKey = attemptKey
    autoDubVerifiedLanguageCode = null
    autoDubLog.i {
        "embedded track index=${track.index} label=${track.label.orEmpty()} language=${track.language.orEmpty()}"
    }
    if (selectedAudioIndex != track.index) {
        isUserExplicitAudioSelection = true
        preferredAudioSelectionApplied = true
        selectedAudioIndex = track.index
        playerController?.selectAudioTrack(track.index)
    }
}
