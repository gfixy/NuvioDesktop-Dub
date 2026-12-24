package com.nuvio.app.features.player

import com.nuvio.app.features.addons.RawHttpResponse
import com.nuvio.app.features.player.desktop.DesktopSubtitleTranslationEngine
import com.nuvio.app.features.player.desktop.DesktopTranslatedSubtitleStore
import java.io.File
import java.net.URLDecoder
import java.nio.charset.Charset
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive

class DesktopSubtitleTranslationEngineTest {

    private val sourceSrt = """
        1
        00:00:01,000 --> 00:00:03,000
        Hello <i>world</i>

        2
        00:00:04,000 --> 00:00:06,000
        Second line
    """.trimIndent()

    private val plainSrt = """
        1
        00:00:01,000 --> 00:00:03,000
        Hello world

        2
        00:00:04,000 --> 00:00:06,000
        Second line
    """.trimIndent()

    @Test
    fun translatesSrtAndReportsMonotonicProgress() = runTest {
        val cacheDir = createTempDirectory("subtitle-translation-srt").toFile()
        try {
            val translationRequests = mutableListOf<Pair<String, String>>()
            val engine = DesktopSubtitleTranslationEngine(
                httpRequest = { method, url, _, body, _ ->
                    translationRequests += method to url
                    assertEquals("POST", method)
                    assertEquals("de", targetLanguageFrom(url))
                    rawResponse(jsonArray(formValues(body).map { "DE:$it" }))
                },
                sourceBytesReader = { url, _, _ ->
                    assertEquals(sourceUrl("srt"), url)
                    sourceSrt.toByteArray()
                },
                cacheDirProvider = { cacheDir },
            )
            val progress = mutableListOf<Int>()

            val path = engine.translate(sourceUrl("srt"), emptyMap(), "German", progress::add)

            val file = File(assertNotNull(path))
            assertTrue(file.isFile)
            assertEquals(cacheDir, file.parentFile)
            assertEquals("srt", file.extension)
            assertTrue(file.name.startsWith("translated_"))
            assertTrue(file.name.endsWith("_de.srt"))
            val translated = file.readText()
            assertTrue(translated.contains("00:00:01,000 --> 00:00:03,000"))
            assertTrue(translated.contains("00:00:04,000 --> 00:00:06,000"))
            assertTrue(translated.contains("DE:Hello world"))
            assertTrue(translated.contains("DE:Second line"))
            assertFalse(translated.contains("<i>"))
            assertEquals(1, translationRequests.size)
            assertTrue(translationRequests.single().second.contains("translate_a/t"))
            assertEquals(listOf(0, 100, 100), progress)
        } finally {
            cacheDir.deleteRecursively()
        }
    }

    @Test
    fun decodesWindows1251RussianSubtitlesBeforeTranslating() = runTest {
        val cacheDir = createTempDirectory("subtitle-translation-cp1251").toFile()
        try {
            val russianSrt = """
                1
                00:00:01,000 --> 00:00:03,000
                Привет, мир

                2
                00:00:04,000 --> 00:00:06,000
                Это тест субтитров
            """.trimIndent()
            val cp1251 = Charset.forName("windows-1251")
            val requestedLines = mutableListOf<String>()
            val engine = DesktopSubtitleTranslationEngine(
                httpRequest = { _, _, _, body, _ ->
                    val values = formValues(body)
                    requestedLines += values
                    rawResponse(jsonArray(values.map { "TR:$it" }))
                },
                sourceBytesReader = { _, _, _ -> russianSrt.toByteArray(cp1251) },
                cacheDirProvider = { cacheDir },
            )

            val path = engine.translate(sourceUrl("srt"), emptyMap(), "tr", languageHint = "ru")

            val translated = File(assertNotNull(path)).readText()
            assertEquals(listOf("Привет, мир", "Это тест субтитров"), requestedLines)
            assertTrue(translated.contains("TR:Привет, мир"))
            assertTrue(translated.contains("TR:Это тест субтитров"))
            assertFalse(translated.contains('\uFFFD'))
        } finally {
            cacheDir.deleteRecursively()
        }
    }

    @Test
    fun splitsLongSubtitleIntoChunksAndReportsProgressPerChunk() = runTest {
        val cacheDir = createTempDirectory("subtitle-translation-chunks").toFile()
        try {
            val cueCount = 85
            val vtt = "WEBVTT\n\n" + (0 until cueCount).joinToString("\n\n") { index ->
                "00:00:01.000 --> 00:00:02.000\nLine $index"
            }
            val chunkSizes = mutableListOf<Int>()
            val engine = DesktopSubtitleTranslationEngine(
                httpRequest = { _, url, _, body, _ ->
                    assertEquals("tr", targetLanguageFrom(url))
                    val values = formValues(body)
                    chunkSizes += values.size
                    rawResponse(jsonArray(values.map { "TR:$it" }))
                },
                sourceBytesReader = { _, _, _ -> vtt.toByteArray() },
                cacheDirProvider = { cacheDir },
            )
            val progress = mutableListOf<Int>()

            val path = engine.translate(sourceUrl("vtt"), emptyMap(), "tr", progress::add)

            val file = File(assertNotNull(path))
            assertEquals("vtt", file.extension)
            assertTrue(file.name.endsWith("_tr.vtt"))
            assertEquals(listOf(40, 40, 5), chunkSizes)
            assertEquals(listOf(0, 33, 66, 100, 100), progress)
            val translated = file.readText()
            assertTrue(translated.startsWith("WEBVTT"))
            assertTrue(translated.contains("TR:Line 0"))
            assertTrue(translated.contains("TR:Line 39"))
            assertTrue(translated.contains("TR:Line 40"))
            assertTrue(translated.contains("TR:Line 84"))
        } finally {
            cacheDir.deleteRecursively()
        }
    }

    @Test
    fun exposesPartiallyTranslatedSubtitleWhileChunksContinue() = runTest {
        val cacheDir = createTempDirectory("subtitle-translation-partial").toFile()
        try {
            val cueCount = 85
            val srt = (0 until cueCount).joinToString("\n\n") { index ->
                val start = index * 2
                val end = start + 1
                "${index + 1}\n00:00:${start.toString().padStart(2, '0')},000 --> 00:00:${end.toString().padStart(2, '0')},000\nLine $index"
            }
            val engine = DesktopSubtitleTranslationEngine(
                httpRequest = { _, _, _, body, _ ->
                    rawResponse(jsonArray(formValues(body).map { "TR:$it" }))
                },
                sourceBytesReader = { _, _, _ -> srt.toByteArray() },
                cacheDirProvider = { cacheDir },
            )
            val partialContents = mutableListOf<String>()

            val path = engine.translate(
                url = sourceUrl("srt"),
                headers = emptyMap(),
                targetLanguage = "tr",
                onPartialPath = { partialPath ->
                    partialContents += File(partialPath).readText()
                },
            )

            assertNotNull(path)
            assertEquals(3, partialContents.size)
            val firstPartial = partialContents.first()
            assertTrue(firstPartial.contains("TR:Line 0"))
            assertTrue(firstPartial.contains("TR:Line 39"))
            assertTrue(firstPartial.contains("\nLine 40\n"))
            assertFalse(firstPartial.contains("TR:Line 40"))
            val lastPartial = partialContents.last()
            assertTrue(lastPartial.contains("TR:Line 84"))
            assertFalse(lastPartial.contains("\nLine 84\n"))
            val finalText = File(path).readText()
            assertTrue(finalText.contains("TR:Line 0"))
            assertTrue(finalText.contains("TR:Line 84"))
            assertTrue(cacheDir.listFiles().orEmpty().none { it.name.startsWith("partial_") })
        } finally {
            cacheDir.deleteRecursively()
        }
    }

    @Test
    fun resumesPartialTranslationFromCheckpointAfterCancellation() = runTest {
        val cacheDir = createTempDirectory("subtitle-translation-resume").toFile()
        try {
            val cueCount = 85
            val srt = (0 until cueCount).joinToString("\n\n") { index ->
                val start = index * 2
                val end = start + 1
                "${index + 1}\n00:00:${start.toString().padStart(2, '0')},000 --> 00:00:${end.toString().padStart(2, '0')},000\nLine $index"
            }
            var firstRequestCount = 0
            val firstEngine = DesktopSubtitleTranslationEngine(
                httpRequest = { _, _, _, body, _ ->
                    firstRequestCount++
                    if (firstRequestCount == 2) throw CancellationException("cancelled")
                    rawResponse(jsonArray(formValues(body).map { "TR:$it" }))
                },
                sourceBytesReader = { _, _, _ -> srt.toByteArray() },
                cacheDirProvider = { cacheDir },
            )
            assertFailsWith<CancellationException> {
                firstEngine.translate(sourceUrl("srt"), emptyMap(), "tr")
            }
            assertEquals(2, firstRequestCount)
            assertTrue(cacheDir.listFiles().orEmpty().any { it.name.startsWith("checkpoint_") })

            val resumedLines = mutableListOf<String>()
            val secondEngine = DesktopSubtitleTranslationEngine(
                httpRequest = { _, _, _, body, _ ->
                    val values = formValues(body)
                    resumedLines += values
                    rawResponse(jsonArray(values.map { "TR:$it" }))
                },
                sourceBytesReader = { _, _, _ -> srt.toByteArray() },
                cacheDirProvider = { cacheDir },
            )
            val progress = mutableListOf<Int>()
            val partialContents = mutableListOf<String>()

            val path = secondEngine.translate(
                url = sourceUrl("srt"),
                headers = emptyMap(),
                targetLanguage = "tr",
                onProgress = progress::add,
                onPartialPath = { partialPath -> partialContents += File(partialPath).readText() },
            )

            assertEquals(45, resumedLines.size)
            assertEquals("Line 40", resumedLines.first())
            assertEquals("Line 84", resumedLines.last())
            assertEquals(listOf(0, 33, 66, 100, 100), progress)
            assertTrue(partialContents.first().contains("TR:Line 0"))
            assertTrue(partialContents.first().contains("TR:Line 39"))
            assertFalse(partialContents.first().contains("TR:Line 40"))
            val finalText = File(assertNotNull(path)).readText()
            assertTrue(finalText.contains("TR:Line 0"))
            assertTrue(finalText.contains("TR:Line 84"))
            val remaining = cacheDir.listFiles().orEmpty().map { it.name }
            assertTrue(remaining.none { it.startsWith("checkpoint_") })
            assertTrue(remaining.none { it.startsWith("partial_") })
            assertTrue(remaining.any { it.startsWith("translated_") })
        } finally {
            cacheDir.deleteRecursively()
        }
    }

    @Test
    fun translatesAssDialogueTextWhileKeepingScriptAndTimingFields() = runTest {
        val cacheDir = createTempDirectory("subtitle-translation-ass").toFile()
        try {
            val ass = """
                [Script Info]
                Title: Demo

                [Events]
                Format: Layer, Start, End, Style, Name, MarginL, MarginR, MarginV, Effect, Text
                Dialogue: 0,0:00:01.00,0:00:04.00,Default,,0,0,0,,{\an8}Hello\Nworld
                Dialogue: 0,0:00:05.00,0:00:08.00,Default,,0,0,0,,Second line
            """.trimIndent()
            val requestedTexts = mutableListOf<List<String>>()
            val engine = DesktopSubtitleTranslationEngine(
                httpRequest = { _, _, _, body, _ ->
                    val values = formValues(body)
                    requestedTexts += values
                    rawResponse(jsonArray(values.map { "TR:$it" }))
                },
                sourceBytesReader = { _, _, _ -> ass.toByteArray() },
                cacheDirProvider = { cacheDir },
            )
            val progress = mutableListOf<Int>()

            val path = engine.translate(sourceUrl("ass"), emptyMap(), "tr", progress::add)

            val lines = File(assertNotNull(path)).readLines()
            assertEquals(listOf(listOf("Hello world", "Second line")), requestedTexts)
            assertEquals(listOf(0, 100, 100), progress)
            assertTrue(lines.contains("[Script Info]"))
            assertTrue(lines.contains("Title: Demo"))
            assertTrue(lines.contains("Format: Layer, Start, End, Style, Name, MarginL, MarginR, MarginV, Effect, Text"))
            assertTrue(lines.contains("Dialogue: 0,0:00:01.00,0:00:04.00,Default,,0,0,0,,TR:Hello world"))
            assertTrue(lines.contains("Dialogue: 0,0:00:05.00,0:00:08.00,Default,,0,0,0,,TR:Second line"))
        } finally {
            cacheDir.deleteRecursively()
        }
    }

    @Test
    fun reusesCachedTranslationAndSeparatesLanguagesAndSourceContent() = runTest {
        val cacheDir = createTempDirectory("subtitle-translation-cache").toFile()
        try {
            var currentSource = sourceSrt
            val translationRequests = mutableListOf<String>()
            val sourceRequests = mutableListOf<String>()
            val engine = DesktopSubtitleTranslationEngine(
                httpRequest = { _, url, _, body, _ ->
                    translationRequests += url
                    val language = targetLanguageFrom(url)
                    rawResponse(jsonArray(formValues(body).map { "$language:$it" }))
                },
                sourceBytesReader = { url, _, _ ->
                    sourceRequests += url
                    currentSource.toByteArray()
                },
                cacheDirProvider = { cacheDir },
            )

            val firstProgress = mutableListOf<Int>()
            val firstPath = engine.translate(sourceUrl("srt"), emptyMap(), "tr", firstProgress::add)
            assertNotNull(firstPath)
            assertEquals(listOf(0, 100, 100), firstProgress)
            assertTrue(File(firstPath).readText().contains("tr:Hello world"))
            assertEquals(1, translationRequests.size)

            val cachedProgress = mutableListOf<Int>()
            val cachedPath = engine.translate(sourceUrl("srt"), emptyMap(), "tr", cachedProgress::add)
            assertEquals(firstPath, cachedPath)
            assertEquals(listOf(0, 100), cachedProgress)
            assertEquals(1, translationRequests.size)
            assertEquals(2, sourceRequests.size)

            val germanProgress = mutableListOf<Int>()
            val germanPath = engine.translate(sourceUrl("srt"), emptyMap(), "de", germanProgress::add)
            assertNotNull(germanPath)
            assertNotEquals(firstPath, germanPath)
            assertTrue(germanPath.endsWith("_de.srt"))
            assertTrue(File(germanPath).readText().contains("de:Hello world"))
            assertEquals(2, translationRequests.size)
            assertEquals("de", targetLanguageFrom(translationRequests.last()))
            assertEquals(listOf(0, 100, 100), germanProgress)

            currentSource = """
                1
                00:00:01,000 --> 00:00:03,000
                Changed line

                2
                00:00:04,000 --> 00:00:06,000
                Second line
            """.trimIndent()
            val changedPath = engine.translate(sourceUrl("srt"), emptyMap(), "tr")
            assertNotNull(changedPath)
            assertNotEquals(firstPath, changedPath)
            assertTrue(File(changedPath).readText().contains("tr:Changed line"))
            assertEquals(3, translationRequests.size)
        } finally {
            cacheDir.deleteRecursively()
        }
    }

    @Test
    fun cachesTheSameSourceSeparatelyForEachSubtitleFormat() = runTest {
        val cacheDir = createTempDirectory("subtitle-translation-format").toFile()
        try {
            val engine = DesktopSubtitleTranslationEngine(
                httpRequest = { _, _, _, body, _ ->
                    rawResponse(jsonArray(formValues(body).map { "TR:$it" }))
                },
                sourceBytesReader = { _, _, _ -> sourceSrt.toByteArray() },
                cacheDirProvider = { cacheDir },
            )

            val srtPath = engine.translate(sourceUrl("srt"), emptyMap(), "tr")
            val vttPath = engine.translate(sourceUrl("vtt"), emptyMap(), "tr")

            assertNotNull(srtPath)
            assertNotNull(vttPath)
            assertNotEquals(srtPath, vttPath)
            assertTrue(srtPath.endsWith("_tr.srt"))
            assertTrue(vttPath.endsWith("_tr.vtt"))
        } finally {
            cacheDir.deleteRecursively()
        }
    }

    @Test
    fun fallsBackToPerLineRequestsWhenBatchResponseSizeMismatches() = runTest {
        val cacheDir = createTempDirectory("subtitle-translation-fallback").toFile()
        try {
            val requestedBatches = mutableListOf<List<String>>()
            val engine = DesktopSubtitleTranslationEngine(
                httpRequest = { _, _, _, body, _ ->
                    val values = formValues(body)
                    requestedBatches += values
                    when (values.size) {
                        2 -> rawResponse("""[["only one"]]""")
                        1 -> rawResponse(jsonArray(listOf("TR:${values.single()}")))
                        else -> error("Unexpected batch size: ${values.size}")
                    }
                },
                sourceBytesReader = { _, _, _ -> sourceSrt.toByteArray() },
                cacheDirProvider = { cacheDir },
            )

            val path = engine.translate(sourceUrl("srt"), emptyMap(), "tr")

            val translated = File(assertNotNull(path)).readText()
            assertTrue(translated.contains("TR:Hello world"))
            assertTrue(translated.contains("TR:Second line"))
            assertEquals(
                listOf(
                    listOf("Hello world", "Second line"),
                    listOf("Hello world"),
                    listOf("Second line"),
                ),
                requestedBatches,
            )
        } finally {
            cacheDir.deleteRecursively()
        }
    }

    @Test
    fun returnsNullWhenTranslationFailsOrResponseIsMalformed() = runTest {
        val cases = listOf(
            500 to "server error",
            200 to "not json",
            200 to "{}",
            200 to "[]",
        )
        for ((status, body) in cases) {
            val cacheDir = createTempDirectory("subtitle-translation-failure").toFile()
            try {
                val engine = DesktopSubtitleTranslationEngine(
                    httpRequest = { _, _, _, _, _ -> rawResponse(body, status) },
                    sourceBytesReader = { _, _, _ -> plainSrt.toByteArray() },
                    cacheDirProvider = { cacheDir },
                )
                val progress = mutableListOf<Int>()

                val path = engine.translate(sourceUrl("srt"), emptyMap(), "tr", progress::add)

                assertNull(path, "Expected failure for status=$status body=$body")
                assertTrue(
                    cacheDir.listFiles().orEmpty().none { it.name.startsWith("translated_") },
                    "No partial cache file should be written for status=$status body=$body",
                )
            } finally {
                cacheDir.deleteRecursively()
            }
        }
    }

    @Test
    fun returnsNullForUnsupportedFormatsMissingSourcesAndEmptySources() = runTest {
        val cacheDir = createTempDirectory("subtitle-translation-source").toFile()
        try {
            val requestedUrls = mutableListOf<String>()
            val engine = DesktopSubtitleTranslationEngine(
                httpRequest = { _, _, _, _, _ -> error("Translation must not be called") },
                sourceBytesReader = { url, _, _ ->
                    requestedUrls += url
                    when (url) {
                        sourceUrl("ttml") -> "<tt><body><p>Hello</p></body></tt>".toByteArray()
                        sourceUrl("missing") -> null
                        sourceUrl("empty") -> "   ".toByteArray()
                        else -> error("Unexpected request: $url")
                    }
                },
                cacheDirProvider = { cacheDir },
            )
            val progress = mutableListOf<Int>()

            assertNull(engine.translate(sourceUrl("ttml"), emptyMap(), "tr", progress::add))
            assertEquals(listOf(0), progress)
            assertNull(engine.translate(sourceUrl("missing"), emptyMap(), "tr"))
            assertNull(engine.translate(sourceUrl("empty"), emptyMap(), "tr"))
            assertEquals(
                listOf(sourceUrl("ttml"), sourceUrl("missing"), sourceUrl("empty")),
                requestedUrls,
            )
            assertTrue(cacheDir.listFiles().orEmpty().isEmpty())
        } finally {
            cacheDir.deleteRecursively()
        }
    }

    @Test
    fun cancellationDuringChunkedTranslationPropagatesAndWritesNoCacheFile() = runTest {
        val cacheDir = createTempDirectory("subtitle-translation-cancel").toFile()
        try {
            val cueCount = 85
            val vtt = "WEBVTT\n\n" + (0 until cueCount).joinToString("\n\n") { index ->
                "00:00:01.000 --> 00:00:02.000\nLine $index"
            }
            var translationRequestCount = 0
            val engine = DesktopSubtitleTranslationEngine(
                httpRequest = { _, _, _, body, _ ->
                    translationRequestCount++
                    if (translationRequestCount == 2) {
                        throw CancellationException("cancelled")
                    }
                    rawResponse(jsonArray(formValues(body).map { "TR:$it" }))
                },
                sourceBytesReader = { _, _, _ -> vtt.toByteArray() },
                cacheDirProvider = { cacheDir },
            )
            val progress = mutableListOf<Int>()

            assertFailsWith<CancellationException> {
                engine.translate(sourceUrl("vtt"), emptyMap(), "tr", progress::add)
            }

            assertEquals(2, translationRequestCount)
            assertEquals(listOf(0, 33), progress)
            assertTrue(cacheDir.listFiles().orEmpty().none { it.name.startsWith("translated_") })
        } finally {
            cacheDir.deleteRecursively()
        }
    }

    @Test
    fun translatesExtractedPrefixAndReusesCheckpointForFullSubtitle() = runTest {
        val cacheDir = createTempDirectory("subtitle-translation-progressive").toFile()
        try {
            val requestedLines = mutableListOf<String>()
            val engine = DesktopSubtitleTranslationEngine(
                httpRequest = { _, _, _, body, _ ->
                    val values = formValues(body)
                    requestedLines += values
                    rawResponse(jsonArray(values.map { "TR:$it" }))
                },
                sourceBytesReader = { _, _, _ -> null },
                cacheDirProvider = { cacheDir },
            )
            val checkpoint = File(cacheDir, "checkpoint_extract_demo.json")
            val prefix = """
                1
                00:00:01,000 --> 00:00:03,000
                Hello world

                2
                00:00:04,000 --> 00:00:06,000
                Second line
            """.trimIndent()
            val progressiveOutputs = mutableListOf<String>()

            engine.translateTimedTextProgressively(
                content = prefix,
                targetLanguage = "tr",
                checkpointFile = checkpoint,
                onTranslated = progressiveOutputs::add,
            )

            val shown = progressiveOutputs.last()
            assertTrue(shown.contains("TR:Hello world"))
            assertTrue(shown.contains("TR:Second line"))
            assertTrue(checkpoint.isFile)

            val full = """
                $prefix

                3
                00:00:07,000 --> 00:00:09,000
                Third line
            """.trimIndent()
            val path = engine.translateContent(
                content = full,
                format = "srt",
                targetLanguage = "tr",
                seedCheckpointFile = checkpoint,
            )

            val translated = File(assertNotNull(path)).readText()
            assertTrue(translated.contains("TR:Hello world"))
            assertTrue(translated.contains("TR:Second line"))
            assertTrue(translated.contains("TR:Third line"))
            assertEquals(listOf("Hello world", "Second line", "Third line"), requestedLines)
        } finally {
            cacheDir.deleteRecursively()
        }
    }

    @Test
    fun savedTranslationsPersistInDataStoreAndAreFoundAfterReload() {
        val dir = createTempDirectory("subtitle-translation-store").toFile()
        try {
            val file = File(dir, "translated_demo_tr.srt").apply { writeText("1\n00:00:01,000 --> 00:00:02,000\nMerhaba\n") }
            val store = DesktopTranslatedSubtitleStore { dir }
            val sourceKey = addonSubtitleTranslationSourceKey("https://example.com/demo.srt")
            store.loadIntoState()
            assertNull(store.findPath(sourceKey, "tr"))

            val record = store.save(
                sourceKey = sourceKey,
                targetLanguage = "tr",
                language = "en",
                title = "Demo",
                sourceLabel = "Addon",
                translatedFile = file,
            )
            assertEquals(file.absolutePath, record.filePath)
            assertEquals(file.absolutePath, store.findPath(sourceKey, "tr"))
            assertNull(store.findPath(sourceKey, "de"))

            val reloaded = DesktopTranslatedSubtitleStore { dir }
            assertEquals(file.absolutePath, reloaded.findPath(sourceKey, "tr"))
            reloaded.loadIntoState()
            val saved = SubtitleTranslationState.saved.value
            assertTrue(saved.any { it.sourceKey == sourceKey && it.targetLanguage == "tr" && it.filePath == file.absolutePath })
        } finally {
            SubtitleTranslationState.setSaved(emptyList())
            dir.deleteRecursively()
        }
    }

    private fun sourceUrl(extension: String): String = "https://example.com/subtitles.$extension"

    private fun rawResponse(body: String, status: Int = 200): RawHttpResponse =
        RawHttpResponse(
            status = status,
            statusText = if (status in 200..299) "OK" else "ERROR",
            url = "",
            body = body,
            headers = emptyMap(),
        )

    private fun formValues(body: String): List<String> =
        body.split("&").filter { it.isNotEmpty() }.map { part ->
            URLDecoder.decode(part.removePrefix("q="), "UTF-8")
        }

    private fun targetLanguageFrom(url: String): String =
        URLDecoder.decode(url.substringAfter("&tl=", ""), "UTF-8")

    private fun jsonArray(values: List<String>): String =
        JsonArray(values.map { JsonPrimitive(it) }).toString()
}
