package com.nuvio.app.features.audiosync

import co.touchlab.kermit.Logger
import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.OfflineModelConfig
import com.k2fsa.sherpa.onnx.OfflineRecognizer
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig
import com.k2fsa.sherpa.onnx.OfflineWhisperModelConfig
import com.nuvio.app.core.storage.DesktopStorage
import com.nuvio.app.features.player.AudioDubLanguageVerifier
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.security.MessageDigest

private const val DUB_LANGUAGE_SAMPLE_RATE = 16_000
private const val DUB_CLIP_MS = 25_000L
private const val SHORT_DUB_CLIP_MS = 20_000L
private const val MIN_DECODED_CLIP_MS = 20_000L
private const val MIN_DECODED_CLIP_SAMPLES = DUB_LANGUAGE_SAMPLE_RATE * MIN_DECODED_CLIP_MS / 1_000
private const val DEFAULT_DURATION_ESTIMATE_MS = 45 * 60_000L
private val CLIP_FRACTIONS = listOf(0.15, 0.5, 0.85)

/**
 * Majority language of the clips decoded from a candidate audio file.
 * Returns null when fewer than two clips were decoded; "und" when the clips disagree.
 */
internal fun pickDubLanguageFromClips(languages: List<String?>): String? {
    val valid = languages.mapNotNull { raw ->
        raw?.trim()?.lowercase()?.takeIf { it.isNotEmpty() && it != "und" && it != "unknown" }
    }
    if (valid.size < 2) return null
    val counts = valid.groupingBy { it }.eachCount()
    val best = counts.maxByOrNull { it.value } ?: return null
    return if (best.value >= 2) best.key else "und"
}

/** Start positions (ms) of the clips spread over a file of [durationMs]. */
internal fun dubLanguageClipPositions(durationMs: Long): Pair<Long, List<Long>> {
    val duration = if (durationMs > 0L) durationMs else DEFAULT_DURATION_ESTIMATE_MS
    val clipMs = if (duration >= 3 * DUB_CLIP_MS) DUB_CLIP_MS else SHORT_DUB_CLIP_MS
    val usable = (duration - clipMs).coerceAtLeast(0L)
    val positions = CLIP_FRACTIONS
        .map { (usable * it).toLong() }
        .distinct()
    return clipMs to positions
}

internal object DesktopDubLanguageVerifier : AudioDubLanguageVerifier {
    private val log = Logger.withTag("NuvioDubLanguage")
    private val cacheLock = Any()
    private val cache = HashMap<String, String>()
    private var cacheLoaded = false
    private val recognizerLock = Any()
    private var recognizer: OfflineRecognizer? = null

    override suspend fun detectLanguage(
        cacheKey: String,
        url: String,
        headers: Map<String, String>,
        durationMs: Long,
    ): String? = withContext(Dispatchers.IO) {
        val hash = sha256(cacheKey)
        readCache(hash)?.let { return@withContext it }
        val files = DesktopDubLanguageModel.files() ?: return@withContext null
        val clips = sampleClips(url, headers, durationMs)
        if (clips.isEmpty()) return@withContext "und"
        val languages = clips.map { clip ->
            if (clip.size < MIN_DECODED_CLIP_SAMPLES) {
                null
            } else {
                detectClipLanguage(clip, files)
            }
        }
        // At least two clips must agree on a language; otherwise the candidate is rejected and
        // the next one is tried. The result (including "und") is cached so it is checked once.
        val picked = pickDubLanguageFromClips(languages) ?: "und"
        writeCache(hash, picked)
        picked
    }

    private fun sampleClips(url: String, headers: Map<String, String>, durationMs: Long): List<FloatArray> {
        val (clipMs, positions) = dubLanguageClipPositions(durationMs)
        if (positions.isEmpty()) return emptyList()
        val collector = ClipCollector()
        val request = AudioSyncSpotRequest(
            url = url,
            headers = headers,
            spotsMs = positions,
            spotMs = clipMs,
            targetBytes = 1_000_000_000L,
            maxBytes = 1_000_000_000L,
            minSpotMs = clipMs,
            audioLanguage = null,
        )
        val result = LibmpvSpotReader.read(request, collector)
        if (result.sampled <= 0) {
            log.d { "no dub language clips decoded (${result.failure ?: "no audio"})" }
            return emptyList()
        }
        return collector.clips
    }

    private fun detectClipLanguage(samples: FloatArray, files: DesktopDubLanguageModel.ModelFiles): String? {
        val active = synchronized(recognizerLock) {
            recognizer ?: createRecognizer(files).also { recognizer = it }
        }
        return synchronized(recognizerLock) {
            val stream = active.createStream()
            try {
                stream.acceptWaveform(samples, DUB_LANGUAGE_SAMPLE_RATE)
                active.decode(stream)
                active.getResult(stream).lang?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
            } catch (failure: Exception) {
                log.w { "Whisper language detection failed: ${failure.message}" }
                null
            } finally {
                stream.release()
            }
        }
    }

    private fun createRecognizer(files: DesktopDubLanguageModel.ModelFiles): OfflineRecognizer =
        OfflineRecognizer(
            OfflineRecognizerConfig.builder()
                .setFeatureConfig(
                    FeatureConfig.builder()
                        .setSampleRate(DUB_LANGUAGE_SAMPLE_RATE)
                        .setFeatureDim(80)
                        .build(),
                )
                .setOfflineModelConfig(
                    OfflineModelConfig.builder()
                        .setWhisper(
                            OfflineWhisperModelConfig.builder()
                                .setEncoder(files.encoder)
                                .setDecoder(files.decoder)
                                // Empty means detect the language from the audio; the builder
                                // defaults to English otherwise.
                                .setLanguage("")
                                .setTask("transcribe")
                                .build(),
                        )
                        .setTokens(files.tokens)
                        .setNumThreads((Runtime.getRuntime().availableProcessors() / 2).coerceIn(1, 4))
                        .setModelType("whisper")
                        .setProvider("cpu")
                        .build(),
                )
                .setDecodingMethod("greedy_search")
                .build(),
        )

    private fun cacheFile(): File =
        DesktopStorage.rootDir.resolve("audiosync/dub-language-cache.txt").toFile()

    private fun loadCacheLocked() {
        if (cacheLoaded) return
        cacheLoaded = true
        runCatching {
            val file = cacheFile()
            if (!file.isFile) return
            file.readLines().forEach { line ->
                val separator = line.indexOf('=')
                if (separator <= 0) return@forEach
                val key = line.substring(0, separator).trim()
                val value = line.substring(separator + 1).trim()
                if (key.isNotEmpty() && value.isNotEmpty()) cache[key] = value
            }
        }.onFailure { log.w { "could not read dub language cache: ${it.message}" } }
    }

    private fun readCache(hash: String): String? = synchronized(cacheLock) {
        loadCacheLocked()
        cache[hash]
    }

    private fun writeCache(hash: String, language: String) = synchronized(cacheLock) {
        loadCacheLocked()
        cache[hash] = language
        runCatching {
            val file = cacheFile()
            file.parentFile?.mkdirs()
            val partial = File(file.path + ".part")
            partial.writeText(cache.entries.joinToString("\n") { "${it.key}=${it.value}" } + "\n")
            file.delete()
            if (!partial.renameTo(file)) {
                file.writeText(partial.readText())
                partial.delete()
            }
        }.onFailure { log.w { "could not save dub language cache: ${it.message}" } }
    }

    private fun sha256(value: String): String =
        MessageDigest.getInstance("SHA-256")
            .digest(value.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }

    private class ClipCollector : AudioSyncSpotSink {
        val clips = ArrayList<FloatArray>()
        private var samples = FloatArray(DUB_LANGUAGE_SAMPLE_RATE * 25)
        private var size = 0

        override fun isCancelled(): Boolean = false

        override fun onPcm(samples: FloatArray, count: Int, sampleRate: Int, timeUs: Long) {
            if (count <= 0) return
            val needed = size + count
            if (needed > this.samples.size) {
                var nextSize = this.samples.size.coerceAtLeast(1)
                while (nextSize < needed) nextSize *= 2
                this.samples = this.samples.copyOf(nextSize)
            }
            System.arraycopy(samples, 0, this.samples, size, count)
            size = needed
        }

        override fun onSpotEnd() {
            if (size > 0) clips.add(samples.copyOf(size))
            samples = FloatArray(DUB_LANGUAGE_SAMPLE_RATE * 25)
            size = 0
        }
    }
}
