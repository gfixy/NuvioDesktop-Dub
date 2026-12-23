package com.nuvio.app.features.player.desktop

import com.nuvio.app.core.storage.DesktopStorage
import com.nuvio.app.features.addons.httpRequestRaw
import com.nuvio.app.features.player.PlayerSubtitleCueParser
import java.io.File
import java.net.URLDecoder
import java.net.URLEncoder
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive

/**
 * Translates external (addon) subtitles to Turkish in the background.
 * The result is cached on disk and returned as a local file path that mpv can load.
 */
internal object DesktopSubtitleTranslator {
    private const val TARGET_LANGUAGE = "tr"
    private const val TRANSLATE_ENDPOINT =
        "https://clients5.google.com/translate_a/t?client=dict-chrome-ex&sl=auto&tl=tr"
    private const val MAX_CHUNK_CHARS = 3_000
    private const val MAX_CHUNK_CUES = 40
    private const val MAX_SUBTITLE_BYTES = 8 * 1024 * 1024
    private const val MAX_TRANSLATION_RESPONSE_BYTES = 2 * 1024 * 1024

    private val defaultAssFormatFields = listOf(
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

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }
    private val requestId = AtomicLong(0L)
    private var job: Job? = null

    fun cancel() {
        requestId.incrementAndGet()
        job?.cancel()
        job = null
    }

    fun translateAsync(
        url: String,
        headers: Map<String, String>,
        onTranslated: (String) -> Unit,
    ) {
        val id = requestId.incrementAndGet()
        job?.cancel()
        job = scope.launch {
            val path = try {
                translateToFile(url, headers)
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                null
            } ?: return@launch
            if (requestId.get() != id) return@launch
            onTranslated(path)
        }
    }

    private suspend fun translateToFile(url: String, headers: Map<String, String>): String? {
        val original = readSubtitleSource(url, headers)?.takeIf { it.isNotBlank() } ?: return null
        val format = PlayerSubtitleCueParser.fileExtension(original, url)
        if (format != "srt" && format != "vtt" && format != "ass") return null

        val cacheDir = DesktopStorage.cacheDir.resolve("subtitles").toFile().also { it.mkdirs() }
        val cacheKey = sha1Hex("$TARGET_LANGUAGE\n$format\n$original")
        val target = File(cacheDir, "translated_${cacheKey}_$TARGET_LANGUAGE.$format")
        if (target.isFile && target.length() > 0L) return target.absolutePath

        val translated = when (format) {
            "ass" -> translateAss(original)
            else -> translateTimedText(original)
        } ?: return null
        if (translated == original) return null

        val temp = File(cacheDir, "${target.name}.tmp")
        temp.writeText(translated, Charsets.UTF_8)
        if (!temp.renameTo(target)) {
            temp.delete()
            return null
        }
        return target.absolutePath
    }

    private suspend fun readSubtitleSource(url: String, headers: Map<String, String>): String? {
        if (url.startsWith("http://", ignoreCase = true) ||
            url.startsWith("https://", ignoreCase = true)
        ) {
            val response = httpRequestRaw(
                method = "GET",
                url = url,
                headers = headers + mapOf("Accept" to "*/*"),
                body = "",
                maxResponseBodyBytes = MAX_SUBTITLE_BYTES,
            )
            if (response.status !in 200..299) return null
            return response.body.removeSuffix("\n...[truncated]")
        }
        val decodedUrl = url.removePrefix("file://").let { stripped ->
            runCatching { URLDecoder.decode(stripped, "UTF-8") }.getOrDefault(stripped)
        }
        val file = File(url).takeIf { it.isFile }
            ?: File(decodedUrl).takeIf { it.isFile }
            ?: return null
        return runCatching { file.readText(Charsets.UTF_8) }.getOrNull()
    }

    private data class CueTextEdit(
        val lineIndex: Int,
        val extraLineCount: Int,
        val text: String,
    )

    private suspend fun translateTimedText(content: String): String? {
        val normalized = content.replace("\r\n", "\n").replace('\r', '\n')
        val lines = normalized.split('\n').toMutableList()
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

        val translations = translateBatch(edits.map { cleanMarkup(it.text) }) ?: return null
        for (editIndex in edits.indices.reversed()) {
            val edit = edits[editIndex]
            val translated = translations[editIndex]?.trim().orEmpty()
            if (translated.isBlank()) continue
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

    private suspend fun translateAss(content: String): String? {
        val normalized = content.replace("\r\n", "\n").replace('\r', '\n')
        val lines = normalized.split('\n').toMutableList()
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

        val translations = translateBatch(edits.map { it.text }) ?: return null
        for (editIndex in edits.indices) {
            val translated = translations[editIndex]?.trim().orEmpty()
            if (translated.isBlank()) continue
            val edit = edits[editIndex]
            lines[edit.lineIndex] = edit.prefix + translated.replace("\n", "\\N")
        }
        return lines.joinToString("\n")
    }

    private suspend fun translateBatch(texts: List<String>): List<String>? {
        val result = MutableList(texts.size) { texts[it] }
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
            if (chunkIndices.isNotEmpty()) {
                val translatedChunk = requestTranslations(chunkIndices.map { texts[it] })
                    ?: return null
                chunkIndices.forEachIndexed { position, originalIndex ->
                    val value = translatedChunk.getOrNull(position)
                    if (!value.isNullOrBlank()) result[originalIndex] = value
                }
            }
            index = end
        }
        return result
    }

    private suspend fun requestTranslations(lines: List<String>): List<String>? {
        val body = lines.joinToString("&") { line ->
            "q=" + URLEncoder.encode(line, "UTF-8")
        }
        val response = httpRequestRaw(
            method = "POST",
            url = TRANSLATE_ENDPOINT,
            headers = mapOf(
                "Accept" to "application/json",
                "Content-Type" to "application/x-www-form-urlencoded; charset=UTF-8",
            ),
            body = body,
            maxResponseBodyBytes = MAX_TRANSLATION_RESPONSE_BYTES,
        )
        if (response.status !in 200..299) return null
        val root = runCatching { json.parseToJsonElement(response.body) }.getOrNull() ?: return null
        val array = root as? JsonArray ?: return null
        if (array.size != lines.size) {
            if (lines.size > 1) {
                return lines.map { line ->
                    requestTranslations(listOf(line))?.firstOrNull() ?: line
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

    private fun sha1Hex(value: String): String =
        MessageDigest.getInstance("SHA-1")
            .digest(value.toByteArray(Charsets.UTF_8))
            .joinToString("") { byte -> "%02x".format(byte) }
}
