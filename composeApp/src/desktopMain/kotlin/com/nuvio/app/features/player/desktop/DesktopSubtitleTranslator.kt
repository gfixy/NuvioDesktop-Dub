package com.nuvio.app.features.player.desktop

import com.nuvio.app.core.storage.DesktopStorage
import com.nuvio.app.features.addons.RawHttpResponse
import com.nuvio.app.features.addons.desktopHttpClient
import com.nuvio.app.features.addons.httpRequestRaw
import com.nuvio.app.features.autosync.SubtitleCharsetDetector
import com.nuvio.app.features.player.DEFAULT_SUBTITLE_TRANSLATION_LANGUAGE
import com.nuvio.app.features.player.PlayerSubtitleCueParser
import com.nuvio.app.features.player.SubtitleTranslationState
import com.nuvio.app.features.player.addonSubtitleTranslationSourceKey
import com.nuvio.app.features.player.builtinSubtitleTranslationSourceKey
import com.nuvio.app.features.player.normalizeSubtitleTranslationLanguage
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.URLDecoder
import java.net.URLEncoder
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.Request

/**
 * Translates subtitles to the configured target language in the background.
 * The result is saved in the app data folder and returned as a local file path that mpv can load.
 */
internal object DesktopSubtitleTranslator {
    private const val BUILTIN_SOURCE_LABEL = "builtin"
    private const val EXTRACTION_PROGRESS_PERCENT = 40
    private const val EXTRACT_PROGRESS_PERCENT = 50

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val requestId = AtomicLong(0L)
    private var job: Job? = null
    private val engine = DesktopSubtitleTranslationEngine()
    private val store = DesktopTranslatedSubtitleStore()
    private var loaded = false

    fun ensureLoaded() {
        val shouldLoad = synchronized(this) {
            if (loaded) false else {
                loaded = true
                true
            }
        }
        if (shouldLoad) store.loadIntoState()
    }

    fun findSavedPath(sourceKey: String, targetLanguage: String): String? {
        ensureLoaded()
        return store.findPath(sourceKey, targetLanguage)?.takeIf { File(it).isFile }
    }

    fun cancel() {
        requestId.incrementAndGet()
        job?.cancel()
        job = null
    }

    fun translateAddonAsync(
        url: String,
        headers: Map<String, String>,
        targetLanguage: String,
        onProgress: (Int) -> Unit,
        onPartial: (String) -> Unit = {},
        onTranslated: (String?) -> Unit,
    ) {
        ensureLoaded()
        val id = requestId.incrementAndGet()
        job?.cancel()
        val language = normalizeSubtitleTranslationLanguage(targetLanguage)
            ?: DEFAULT_SUBTITLE_TRANSLATION_LANGUAGE
        val sourceKey = addonSubtitleTranslationSourceKey(url)
        job = scope.launch {
            val savedPath = store.findPath(sourceKey, language)?.takeIf { File(it).isFile }
            if (savedPath != null) {
                if (requestId.get() == id) onTranslated(savedPath)
                return@launch
            }
            val path = try {
                engine.translate(
                    url = url,
                    headers = headers,
                    targetLanguage = language,
                    onProgress = { progress -> if (requestId.get() == id) onProgress(progress) },
                    onPartialPath = { path -> if (requestId.get() == id) onPartial(path) },
                )
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                null
            }
            if (requestId.get() != id) return@launch
            if (path != null) {
                val record = store.save(
                    sourceKey = sourceKey,
                    targetLanguage = language,
                    language = "",
                    title = "",
                    sourceLabel = "",
                    translatedFile = File(path),
                )
                SubtitleTranslationState.upsertSaved(record)
            }
            onTranslated(path)
        }
    }

    fun translateBuiltinAsync(
        mediaUrl: String,
        headers: Map<String, String>,
        trackId: String,
        language: String,
        label: String,
        targetLanguage: String,
        onProgress: (Int) -> Unit,
        onPartial: (String) -> Unit = {},
        onTranslated: (String?) -> Unit,
        mediaIdentity: String? = null,
    ) {
        ensureLoaded()
        val id = requestId.incrementAndGet()
        job?.cancel()
        val target = normalizeSubtitleTranslationLanguage(targetLanguage)
            ?: DEFAULT_SUBTITLE_TRANSLATION_LANGUAGE
        val sourceKey = builtinSubtitleTranslationSourceKey(
            mediaIdentity?.takeIf { it.isNotBlank() } ?: mediaUrl,
            trackId,
        )
        val legacySourceKey = builtinSubtitleTranslationSourceKey(mediaUrl, trackId)
            .takeIf { it != sourceKey }
        job = scope.launch {
            val savedPath = store.findPath(sourceKey, target)?.takeIf { File(it).isFile }
            if (savedPath != null) {
                if (requestId.get() == id) onTranslated(savedPath)
                return@launch
            }
            val extractionCheckpoint = store.extractionCheckpointFile(sourceKey, target)
        val extractionPartialPrefix = "partial_extract_${subtitleTranslationSha1Hex("$sourceKey\n$target")}"
        var extractionPartialIndex = 0
        val writeExtractionPartial: (String) -> Unit = { translatedText ->
            if (requestId.get() == id) {
                extractionPartialIndex++
                writePartialSrtFile(
                    cacheDir = store.subtitlesDirectoryFile(),
                    prefix = extractionPartialPrefix,
                    index = extractionPartialIndex,
                    language = target,
                    content = translatedText,
                )?.let { partialFile -> onPartial(partialFile.absolutePath) }
            }
        }
        val path = try {
                val extracted = loadOrExtractBuiltin(
                    mediaUrl = mediaUrl,
                    headers = headers,
                    trackId = trackId,
                    label = label,
                    language = language,
                    sourceKey = sourceKey,
                    legacySourceKey = legacySourceKey,
                    extractionCheckpoint = extractionCheckpoint,
                    onProgress = { progress ->
                        if (requestId.get() == id) {
                            onProgress((progress * EXTRACTION_PROGRESS_PERCENT) / 100)
                        }
                    },
                    onPartialSrt = { srtPrefix ->
                        runBlocking {
                            engine.translateTimedTextProgressively(
                                content = srtPrefix,
                                targetLanguage = target,
                                checkpointFile = extractionCheckpoint,
                                onProgress = { progress ->
                                    if (requestId.get() == id) {
                                        onProgress(
                                            EXTRACTION_PROGRESS_PERCENT +
                                                (progress * (EXTRACT_PROGRESS_PERCENT - EXTRACTION_PROGRESS_PERCENT)) / 100,
                                        )
                                    }
                                },
                                onTranslated = writeExtractionPartial,
                            )
                        }
                    },
                )
                if (extracted == null) {
                    null
                } else {
                    engine.translateContent(
                        content = extracted.first,
                        format = extracted.second,
                        targetLanguage = target,
                        onProgress = { progress ->
                            if (requestId.get() == id) {
                                onProgress(
                                    EXTRACT_PROGRESS_PERCENT +
                                        (progress * (100 - EXTRACT_PROGRESS_PERCENT)) / 100,
                                )
                            }
                        },
                        languageHint = language,
                        onPartialPath = { path -> if (requestId.get() == id) onPartial(path) },
                        seedCheckpointFile = extractionCheckpoint,
                    )
                }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                null
            }
            if (requestId.get() != id) return@launch
            if (path != null) {
                extractionCheckpoint.delete()
                store.subtitlesDirectoryFile().listFiles()
                    ?.filter { it.name.startsWith("${extractionPartialPrefix}_") }
                    ?.forEach { it.delete() }
                val record = store.save(
                    sourceKey = sourceKey,
                    targetLanguage = target,
                    language = language,
                    title = label,
                    sourceLabel = BUILTIN_SOURCE_LABEL,
                    translatedFile = File(path),
                )
                SubtitleTranslationState.upsertSaved(record)
            }
            onTranslated(path)
        }
    }

    private suspend fun loadOrExtractBuiltin(
        mediaUrl: String,
        headers: Map<String, String>,
        trackId: String,
        label: String,
        language: String,
        sourceKey: String,
        legacySourceKey: String? = null,
        extractionCheckpoint: File? = null,
        onProgress: (Int) -> Unit,
        onPartialSrt: ((String) -> Unit)? = null,
    ): Pair<String, String>? {
        val sourceCacheFiles = listOfNotNull(
            store.sourceCacheFile(sourceKey, "srt"),
            legacySourceKey?.let { store.sourceCacheFile(it, "srt") },
        )
        for (sourceCacheFile in sourceCacheFiles) {
            if (sourceCacheFile.isFile && sourceCacheFile.length() > 0L) {
                val cached = runCatching { sourceCacheFile.readText(Charsets.UTF_8) }.getOrNull()
                if (!cached.isNullOrBlank()) {
                    onProgress(100)
                    return cached to "srt"
                }
            }
        }
        val sourceCache = sourceCacheFiles.first()
        val extracted = DesktopEmbeddedSubtitleExtractor.extract(
            mediaUrl = mediaUrl,
            headers = headers,
            trackId = trackId,
            trackLabel = label,
            languageHint = language,
            onProgress = onProgress,
            onPartialSrt = if (extractionCheckpoint != null) onPartialSrt else null,
        ) ?: return null
        runCatching {
            val temp = File(sourceCache.parentFile, "${sourceCache.name}.tmp")
            temp.writeText(extracted.content, Charsets.UTF_8)
            if (temp.isFile && !temp.renameTo(sourceCache)) {
                sourceCache.writeText(extracted.content, Charsets.UTF_8)
                temp.delete()
            }
        }
        return extracted.content to extracted.format
    }
}

internal fun writePartialSrtFile(
    cacheDir: File,
    prefix: String,
    index: Int,
    language: String,
    content: String,
): File? {
    if (!cacheDir.isDirectory && !cacheDir.mkdirs()) return null
    val partial = File(cacheDir, "${prefix}_${index}_$language.srt")
    val partialTemp = File(cacheDir, "${partial.name}.tmp")
    val written = runCatching {
        partialTemp.writeText(content, Charsets.UTF_8)
        if (partialTemp.renameTo(partial)) {
            true
        } else {
            partialTemp.delete()
            false
        }
    }.getOrDefault(false)
    return partial.takeIf { written }
}

internal class DesktopSubtitleTranslationEngine(
    private val httpRequest: suspend (
        method: String,
        url: String,
        headers: Map<String, String>,
        body: String,
        maxResponseBodyBytes: Int,
    ) -> RawHttpResponse = { method, url, headers, body, maxResponseBodyBytes ->
        httpRequestRaw(
            method = method,
            url = url,
            headers = headers,
            body = body,
            maxResponseBodyBytes = maxResponseBodyBytes,
        )
    },
    private val sourceBytesReader: suspend (
        url: String,
        headers: Map<String, String>,
        maxBytes: Int,
    ) -> ByteArray? = ::readSubtitleUrlBytes,
    private val cacheDirProvider: () -> File = {
        DesktopStorage.rootDir.resolve("subtitles").toFile()
    },
) {
    private companion object {
        const val TRANSLATE_ENDPOINT_BASE =
            "https://clients5.google.com/translate_a/t?client=dict-chrome-ex&sl=auto&tl="
        const val MAX_CHUNK_CHARS = 3_000
        const val MAX_CHUNK_CUES = 40
        const val MAX_SUBTITLE_BYTES = 8 * 1024 * 1024
        const val MAX_TRANSLATION_RESPONSE_BYTES = 2 * 1024 * 1024

        val defaultAssFormatFields = listOf(
            "Layer",
            "Start",
            "End",
            "Style",
            "Name",
            "MarginL",
            "MarginR",
            "MarginV",
            "Effect",
            "Text",
        )
    }

    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    suspend fun translate(
        url: String,
        headers: Map<String, String>,
        targetLanguage: String = DEFAULT_SUBTITLE_TRANSLATION_LANGUAGE,
        onProgress: (Int) -> Unit = {},
        languageHint: String? = null,
        onPartialPath: ((String) -> Unit)? = null,
    ): String? {
        onProgress(0)
        val bytes = sourceBytesReader(url, headers, MAX_SUBTITLE_BYTES)
            ?.takeIf { it.isNotEmpty() }
            ?: return null
        val original = decodeSubtitleBytes(bytes, languageHint)
            ?.takeIf { it.isNotBlank() }
            ?: return null
        val format = PlayerSubtitleCueParser.fileExtension(original, url)
        if (format != "srt" && format != "vtt" && format != "ass") return null
        return translateContent(
            content = original,
            format = format,
            targetLanguage = targetLanguage,
            onProgress = onProgress,
            languageHint = languageHint,
            onPartialPath = onPartialPath,
        )
    }

    suspend fun translateContent(
        content: String,
        format: String,
        targetLanguage: String = DEFAULT_SUBTITLE_TRANSLATION_LANGUAGE,
        onProgress: (Int) -> Unit = {},
        languageHint: String? = null,
        onPartialPath: ((String) -> Unit)? = null,
        seedCheckpointFile: File? = null,
    ): String? {
        val language = normalizeSubtitleTranslationLanguage(targetLanguage)
            ?: DEFAULT_SUBTITLE_TRANSLATION_LANGUAGE
        val normalizedFormat = format.lowercase()
        if (normalizedFormat != "srt" && normalizedFormat != "vtt" && normalizedFormat != "ass") return null
        val original = content
        if (original.isBlank()) return null

        val cacheDir = cacheDirProvider().also { it.mkdirs() }
        val cacheKey = subtitleTranslationSha1Hex("$language\n$normalizedFormat\n$original")
        val target = File(cacheDir, "translated_${cacheKey}_$language.$normalizedFormat")
        if (target.isFile && target.length() > 0L) {
            checkpointFile(cacheDir, cacheKey, language).delete()
            cacheDir.listFiles()
                ?.filter { it.name.startsWith("partial_${cacheKey}_") }
                ?.forEach { it.delete() }
            onProgress(100)
            return target.absolutePath
        }

        cacheDir.listFiles()
            ?.filter { it.name.startsWith("partial_${cacheKey}_") }
            ?.forEach { it.delete() }
        val checkpoint = checkpointFile(cacheDir, cacheKey, language)
        if (seedCheckpointFile != null && seedCheckpointFile.isFile && !checkpoint.isFile) {
            runCatching { seedCheckpointFile.copyTo(checkpoint, overwrite = true) }
        }
        val partialFiles = mutableListOf<File>()
        var partialIndex = 0
        val onPartialContent: ((String) -> Unit)? = onPartialPath?.let { callback ->
            { partialContent: String ->
                partialIndex++
                val partial = File(
                    cacheDir,
                    "partial_${cacheKey}_${partialIndex}_$language.$normalizedFormat",
                )
                val partialTemp = File(cacheDir, "${partial.name}.tmp")
                val written = runCatching {
                    partialTemp.writeText(partialContent, Charsets.UTF_8)
                    if (partialTemp.renameTo(partial)) {
                        true
                    } else {
                        partialTemp.delete()
                        false
                    }
                }.getOrDefault(false)
                if (written) {
                    partialFiles += partial
                    callback(partial.absolutePath)
                }
            }
        }
        // On cancellation or failure the latest checkpoint and partial file stay on disk,
        // so the next session resumes from the translated lines instead of starting over.
        val translated = when (normalizedFormat) {
            "ass" -> translateAss(original, language, onProgress, onPartialContent, checkpoint)
            else -> translateTimedText(original, language, onProgress, onPartialContent, checkpoint)
        } ?: return null
        if (translated == original) return null

        val temp = File(cacheDir, "${target.name}.tmp")
        temp.writeText(translated, Charsets.UTF_8)
        if (!temp.renameTo(target)) {
            temp.delete()
            return null
        }
        checkpoint.delete()
        partialFiles.forEach { it.delete() }
        onProgress(100)
        return target.absolutePath
    }

    private fun checkpointFile(cacheDir: File, cacheKey: String, language: String): File =
        File(cacheDir, "checkpoint_${cacheKey}_$language.json")

    private fun readCheckpoint(file: File, expectedSize: Int): List<String?>? {
        if (!file.isFile) return null
        val parsed = runCatching {
            json.decodeFromString<List<String?>>(file.readText(Charsets.UTF_8))
        }.getOrNull() ?: return null
        if (parsed.size > expectedSize) return null
        // Extraction grows the cue list over time, so an older checkpoint can be shorter.
        return if (parsed.size == expectedSize) parsed else parsed + List(expectedSize - parsed.size) { null }
    }

    private fun writeCheckpoint(file: File, values: List<String?>) {
        runCatching {
            val temp = File(file.parentFile, "${file.name}.tmp")
            temp.writeText(json.encodeToString(values), Charsets.UTF_8)
            Files.move(temp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }
    }

    private fun decodeSubtitleBytes(bytes: ByteArray, languageHint: String?): String? {
        val decoded = SubtitleCharsetDetector.decode(bytes, languageHint = languageHint)
        if (decoded.isNotBlank()) return decoded
        return runCatching { bytes.decodeToString() }.getOrNull()
    }

    private data class CueTextEdit(
        val lineIndex: Int,
        val extraLineCount: Int,
        val text: String,
    )

    private suspend fun translateTimedText(
        content: String,
        targetLanguage: String,
        onProgress: (Int) -> Unit,
        onPartial: ((String) -> Unit)? = null,
        checkpointFile: File? = null,
    ): String? {
        val normalized = content.replace("\r\n", "\n").replace('\r', '\n')
        val lines = normalized.split('\n')
        val edits = mutableListOf<CueTextEdit>()
        var index = 0
        while (index < lines.size) {
            val line = lines[index]
            if (line.contains("-->")) {
                var next = index + 1
                val textLines = mutableListOf<String>()
                while (next < lines.size && lines[next].isNotBlank()) {
                    textLines += lines[next].trim()
                    next++
                }
                if (textLines.isNotEmpty()) {
                    edits += CueTextEdit(
                        lineIndex = index + 1,
                        extraLineCount = textLines.size - 1,
                        text = textLines.joinToString(" "),
                    )
                }
                index = next
            } else {
                index++
            }
        }
        if (edits.isEmpty()) return null

        val translations = translateBatch(
            texts = edits.map { cleanMarkup(it.text) },
            targetLanguage = targetLanguage,
            onProgress = onProgress,
            onPartial = { partial ->
                onPartial?.invoke(buildTimedText(lines, edits, partial))
            },
            initialTranslations = checkpointFile?.let { readCheckpoint(it, edits.size) },
            checkpointFile = checkpointFile,
        ) ?: return null
        return buildTimedText(lines, edits, translations)
    }

    /**
     * Translates a prefix of an SRT that is still being extracted. Already translated cues are read
     * from the checkpoint and pushed out through [onTranslated] right away, so the viewer sees
     * translated lines while the rest of the embedded subtitle is still being extracted.
     */
    suspend fun translateTimedTextProgressively(
        content: String,
        targetLanguage: String,
        checkpointFile: File,
        onProgress: (Int) -> Unit = {},
        onTranslated: (String) -> Unit,
    ) {
        val normalized = content.replace("\r\n", "\n").replace('\r', '\n')
        val lines = normalized.split('\n')
        val edits = mutableListOf<CueTextEdit>()
        var index = 0
        while (index < lines.size) {
            val line = lines[index]
            if (line.contains("-->")) {
                var next = index + 1
                val textLines = mutableListOf<String>()
                while (next < lines.size && lines[next].isNotBlank()) {
                    textLines += lines[next].trim()
                    next++
                }
                if (textLines.isNotEmpty()) {
                    edits += CueTextEdit(
                        lineIndex = index + 1,
                        extraLineCount = textLines.size - 1,
                        text = textLines.joinToString(" "),
                    )
                }
                index = next
            } else {
                index++
            }
        }
        if (edits.isEmpty()) return
        val translations = translateBatch(
            texts = edits.map { cleanMarkup(it.text) },
            targetLanguage = targetLanguage,
            onProgress = onProgress,
            onPartial = { partial ->
                onTranslated(buildTimedText(lines, edits, partial))
            },
            initialTranslations = readCheckpoint(checkpointFile, edits.size),
            checkpointFile = checkpointFile,
        ) ?: return
        onTranslated(buildTimedText(lines, edits, translations))
    }

    private fun buildTimedText(
        sourceLines: List<String>,
        edits: List<CueTextEdit>,
        translations: List<String?>,
    ): String {
        val lines = sourceLines.toMutableList()
        for (editIndex in edits.indices.reversed()) {
            val translated = translations.getOrNull(editIndex)?.trim().orEmpty()
            if (translated.isBlank()) continue
            val edit = edits[editIndex]
            lines[edit.lineIndex] = translated
            repeat(edit.extraLineCount) { lines.removeAt(edit.lineIndex + 1) }
        }
        return lines.joinToString("\n")
    }

    private data class AssEdit(
        val lineIndex: Int,
        val prefix: String,
        val text: String,
    )

    private suspend fun translateAss(
        content: String,
        targetLanguage: String,
        onProgress: (Int) -> Unit,
        onPartial: ((String) -> Unit)? = null,
        checkpointFile: File? = null,
    ): String? {
        val normalized = content.replace("\r\n", "\n").replace('\r', '\n')
        val lines = normalized.split('\n')
        val edits = mutableListOf<AssEdit>()
        var inEvents = false
        var formatFields: List<String>? = null
        for (lineIndex in lines.indices) {
            val line = lines[lineIndex]
            val trimmed = line.trim()
            when {
                trimmed.equals("[Events]", ignoreCase = true) -> {
                    inEvents = true
                    continue
                }
                trimmed.startsWith("[") && trimmed.endsWith("]") -> {
                    inEvents = false
                    continue
                }
                !inEvents -> continue
                trimmed.startsWith("Format:", ignoreCase = true) -> {
                    formatFields = trimmed.substringAfter(':').split(',').map { it.trim() }
                    continue
                }
                !trimmed.startsWith("Dialogue:", ignoreCase = true) -> continue
            }
            val fields = formatFields?.takeIf { it.isNotEmpty() } ?: defaultAssFormatFields
            val textFieldIndex = fields.indexOfFirst { it.equals("Text", ignoreCase = true) }
                .takeIf { it >= 0 } ?: (fields.size - 1)
            val payloadStart = line.indexOf(':') + 1
            val payload = line.substring(payloadStart)
            val textStartOffset = if (textFieldIndex <= 0) {
                0
            } else {
                payload.indexOfNthComma(textFieldIndex) + 1
            }
            if (textStartOffset <= 0) continue
            val cleaned = cleanAssText(payload.substring(textStartOffset))
            if (cleaned.isBlank()) continue
            edits += AssEdit(
                lineIndex = lineIndex,
                prefix = line.substring(0, payloadStart + textStartOffset),
                text = cleaned,
            )
        }
        if (edits.isEmpty()) return null

        val translations = translateBatch(
            texts = edits.map { it.text },
            targetLanguage = targetLanguage,
            onProgress = onProgress,
            onPartial = { partial ->
                onPartial?.invoke(buildAss(lines, edits, partial))
            },
            initialTranslations = checkpointFile?.let { readCheckpoint(it, edits.size) },
            checkpointFile = checkpointFile,
        ) ?: return null
        return buildAss(lines, edits, translations)
    }

    private fun buildAss(
        sourceLines: List<String>,
        edits: List<AssEdit>,
        translations: List<String?>,
    ): String {
        val lines = sourceLines.toMutableList()
        for (editIndex in edits.indices) {
            val translated = translations.getOrNull(editIndex)?.trim().orEmpty()
            if (translated.isBlank()) continue
            val edit = edits[editIndex]
            lines[edit.lineIndex] = edit.prefix + translated.replace("\n", "\\N")
        }
        return lines.joinToString("\n")
    }

    private fun planTranslationChunks(texts: List<String>): List<List<Int>> {
        val chunks = mutableListOf<List<Int>>()
        var index = 0
        while (index < texts.size) {
            var end = index
            var chars = 0
            while (end < texts.size) {
                val next = texts[end]
                if (next.any { it.isLetter() }) {
                    if (end > index && (end - index >= MAX_CHUNK_CUES || chars + next.length > MAX_CHUNK_CHARS)) {
                        break
                    }
                    chars += next.length
                }
                end++
            }
            val chunkIndices = (index until end).filter { texts[it].any { ch -> ch.isLetter() } }
            if (chunkIndices.isNotEmpty()) chunks += chunkIndices
            index = end
        }
        return chunks
    }

    private suspend fun translateBatch(
        texts: List<String>,
        targetLanguage: String,
        onProgress: (Int) -> Unit,
        onPartial: ((List<String?>) -> Unit)? = null,
        initialTranslations: List<String?>? = null,
        checkpointFile: File? = null,
    ): List<String>? {
        val result = MutableList<String?>(texts.size) { index ->
            initialTranslations?.getOrNull(index)?.takeIf { it.isNotBlank() }
        }
        val chunks = planTranslationChunks(texts)
        if (chunks.isEmpty()) return texts
        var doneChunks = chunks.count { chunk -> chunk.all { result[it] != null } }
        if (doneChunks > 0) {
            onProgress((doneChunks * 100) / chunks.size)
            onPartial?.invoke(result.toList())
        }
        for (chunkIndices in chunks) {
            val missingIndices = chunkIndices.filter { result[it] == null }
            if (missingIndices.isEmpty()) continue
            val translatedChunk = requestTranslations(missingIndices.map { texts[it] }, targetLanguage)
                ?: return null
            missingIndices.forEachIndexed { position, originalIndex ->
                val value = translatedChunk.getOrNull(position)
                if (!value.isNullOrBlank()) result[originalIndex] = value
            }
            doneChunks++
            if (checkpointFile != null) writeCheckpoint(checkpointFile, result.toList())
            onProgress((doneChunks * 100) / chunks.size)
            onPartial?.invoke(result.toList())
        }
        return result.mapIndexed { index, value -> value ?: texts[index] }
    }

    private suspend fun requestTranslations(
        lines: List<String>,
        targetLanguage: String,
    ): List<String>? {
        val body = lines.joinToString("&") { line ->
            "q=" + URLEncoder.encode(line, "UTF-8")
        }
        val encodedTarget = URLEncoder.encode(targetLanguage, "UTF-8")
        val response = httpRequest(
            "POST",
            TRANSLATE_ENDPOINT_BASE + encodedTarget,
            mapOf(
                "Accept" to "application/json",
                "Content-Type" to "application/x-www-form-urlencoded; charset=UTF-8",
            ),
            body,
            MAX_TRANSLATION_RESPONSE_BYTES,
        )
        if (response.status !in 200..299) return null
        val root = runCatching { json.parseToJsonElement(response.body) }.getOrNull() ?: return null
        val array = root as? JsonArray ?: return null
        if (array.size != lines.size) {
            if (lines.size > 1) {
                return lines.map { line ->
                    requestTranslations(listOf(line), targetLanguage)?.firstOrNull() ?: line
                }
            }
            return null
        }
        return array.mapIndexed { index, element ->
            when (element) {
                is JsonArray -> element.firstOrNull()?.jsonPrimitive?.contentOrNull
                is JsonPrimitive -> element.contentOrNull
                else -> null
            } ?: lines[index]
        }
    }

    private fun cleanMarkup(text: String): String = text
        .replace(Regex("""<[^>]*>"""), " ")
        .replace(Regex("""\{[^}]*}"""), " ")
        .replace("&nbsp;", " ")
        .replace("&amp;", "&")
        .replace("&lt;", "<")
        .replace("&gt;", ">")
        .replace("&quot;", "\"")
        .replace(Regex("""\s+"""), " ")
        .trim()

    private fun cleanAssText(text: String): String = text
        .replace(Regex("""\{[^}]*}"""), "")
        .replace("\\N", " ")
        .replace("\\n", " ")
        .replace("\\h", " ")
        .replace(Regex("""\s+"""), " ")
        .trim()

    private fun String.indexOfNthComma(n: Int): Int {
        var count = 0
        for (index in indices) {
            if (this[index] == ',') {
                count++
                if (count == n) return index
            }
        }
        return -1
    }
}

private suspend fun readSubtitleUrlBytes(
    url: String,
    headers: Map<String, String>,
    maxBytes: Int,
): ByteArray? = kotlinx.coroutines.withContext(Dispatchers.IO) {
    if (url.startsWith("http://", ignoreCase = true) || url.startsWith("https://", ignoreCase = true)) {
        val requestHeaders = (headers + mapOf("Accept" to "*/*"))
            .filterKeys { key ->
                !key.equals("Accept-Encoding", ignoreCase = true) &&
                    !key.equals("Range", ignoreCase = true)
            }
        val builder = Request.Builder().get()
        if (runCatching { builder.url(url) }.isFailure) return@withContext null
        requestHeaders.forEach { (key, value) ->
            if (key.isNotBlank() && value.isNotBlank()) builder.header(key, value)
        }
        desktopHttpClient.newCall(builder.build()).execute().use { response ->
            if (!response.isSuccessful) return@use null
            val consume = response.body ?: return@use null
            consume.byteStream().use { input ->
                val out = ByteArrayOutputStream(minOf(maxBytes, 64 * 1024))
                val buffer = ByteArray(16 * 1024)
                while (true) {
                    val read = input.read(buffer)
                    if (read <= 0) break
                    if (out.size() + read > maxBytes) return@use null
                    out.write(buffer, 0, read)
                }
                out.toByteArray()
            }
        }
    } else {
        val stripped = url.removePrefix("file://")
        val decoded = runCatching { URLDecoder.decode(stripped, "UTF-8") }.getOrDefault(stripped)
        val file = File(url).takeIf { it.isFile }
            ?: File(decoded).takeIf { it.isFile }
            ?: return@withContext null
        if (file.length() > maxBytes) return@withContext null
        runCatching { file.readBytes() }.getOrNull()
    }
}
