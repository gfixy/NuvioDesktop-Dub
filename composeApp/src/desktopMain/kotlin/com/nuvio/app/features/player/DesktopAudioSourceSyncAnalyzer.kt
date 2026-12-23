package com.nuvio.app.features.player

import com.nuvio.app.features.audiosync.AudioSyncSpotRequest
import com.nuvio.app.features.audiosync.AudioSyncSpotSink
import com.nuvio.app.features.audiosync.LibmpvSpotReader
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * Estimates the offset between two audio tracks by decoding short spots from both URLs with
 * libmpv and cross-correlating their loudness envelopes (speech/music rhythm, language
 * independent). Works on desktop where libmpv is already loaded for playback.
 */
internal object DesktopAudioSourceSyncAnalyzer : AudioSourceSyncAnalyzer {
    private const val SAMPLE_RATE = 16_000
    private const val FRAME_MS = 50
    private const val FRAME_SAMPLES = SAMPLE_RATE * FRAME_MS / 1000
    private const val SPOT_MS = 6_000L
    private const val MAX_LAG_FRAMES = (20_000L / FRAME_MS).toInt()
    private const val MIN_DURATION_MS = 90_000L
    private const val MIN_CONFIDENCE = 0.20f
    private const val MIN_PROMINENCE = 0.03f
    private const val MIN_OFFSET_MS = 60L

    override suspend fun analyzeDelayMs(
        referenceUrl: String,
        referenceHeaders: Map<String, String>,
        targetUrl: String,
        targetHeaders: Map<String, String>,
        durationMs: Long,
    ): Int? = withContext(Dispatchers.IO) {
        if (durationMs < MIN_DURATION_MS) return@withContext null
        val positions = listOf(0.2, 0.45, 0.7)
            .map { (durationMs * it).toLong() }
            .filter { it >= 5_000L && it + SPOT_MS < durationMs }
        if (positions.isEmpty()) return@withContext null

        val pairs = ArrayList<Pair<FloatArray, FloatArray>>()
        for (position in positions) {
            val reference = sampleSpot(referenceUrl, referenceHeaders, position) ?: continue
            val target = sampleSpot(targetUrl, targetHeaders, position) ?: continue
            val normalizedReference = normalizeEnvelope(reference) ?: continue
            val normalizedTarget = normalizeEnvelope(target) ?: continue
            pairs.add(normalizedReference to normalizedTarget)
        }
        if (pairs.isEmpty()) return@withContext null
        estimateDelayMs(pairs)
    }

    private fun estimateDelayMs(pairs: List<Pair<FloatArray, FloatArray>>): Int? {
        val lagCount = MAX_LAG_FRAMES * 2 + 1
        val scores = FloatArray(lagCount)
        for ((reference, target) in pairs) {
            val length = min(reference.size, target.size)
            if (length < 20) continue
            for (lagIndex in 0 until lagCount) {
                val lag = lagIndex - MAX_LAG_FRAMES
                val start = max(0, -lag)
                val end = min(length, length - lag)
                if (end - start < 20) continue
                var sum = 0.0f
                var i = start
                while (i < end) {
                    sum += reference[i] * target[i + lag]
                    i++
                }
                scores[lagIndex] += sum / (end - start)
            }
        }
        var bestIndex = -1
        var bestScore = Float.NEGATIVE_INFINITY
        for (index in scores.indices) {
            val score = scores[index]
            if (score > bestScore) {
                bestScore = score
                bestIndex = index
            }
        }
        val pairCount = pairs.size
        if (bestIndex < 0 || bestScore / pairCount < MIN_CONFIDENCE) return null
        if (bestIndex == 0 || bestIndex == lagCount - 1) return null

        val exclusionFrames = (1_000L / FRAME_MS).toInt()
        var secondScore = Float.NEGATIVE_INFINITY
        for (index in scores.indices) {
            if (abs(index - bestIndex) <= exclusionFrames) continue
            if (scores[index] > secondScore) secondScore = scores[index]
        }
        if (
            secondScore > Float.NEGATIVE_INFINITY &&
            (bestScore - secondScore) / pairCount < MIN_PROMINENCE
        ) return null

        val lagFrames = bestIndex - MAX_LAG_FRAMES
        // Positive lag means the picked audio happens later than the video audio, so it must be
        // played earlier: mpv audio-delay is negative for earlier audio.
        val delayMs = -(lagFrames.toLong() * FRAME_MS)
        if (abs(delayMs) < MIN_OFFSET_MS) return null
        return delayMs.toInt()
    }

    private fun sampleSpot(url: String, headers: Map<String, String>, startMs: Long): FloatArray? {
        val collector = EnvelopeCollector()
        val request = AudioSyncSpotRequest(
            url = url,
            headers = headers,
            spotsMs = listOf(startMs),
            spotMs = SPOT_MS,
            targetBytes = 1_000_000_000L,
            maxBytes = 1_000_000_000L,
            minSpotMs = SPOT_MS,
            audioLanguage = null,
        )
        val result = LibmpvSpotReader.read(request, collector)
        if (result.sampled <= 0) return null
        return collector.spots.firstOrNull()
    }

    private fun normalizeEnvelope(values: FloatArray): FloatArray? {
        if (values.size < 20) return null
        var mean = 0f
        for (value in values) mean += value
        mean /= values.size
        var variance = 0f
        for (value in values) {
            val diff = value - mean
            variance += diff * diff
        }
        variance /= values.size
        val std = sqrt(variance)
        if (std < 1e-4f) return null
        return FloatArray(values.size) { index -> (values[index] - mean) / std }
    }

    private class EnvelopeCollector : AudioSyncSpotSink {
        val spots = ArrayList<FloatArray>()
        private var frames = ArrayList<Float>()
        private var sumSquares = 0.0
        private var frameCount = 0

        override fun isCancelled(): Boolean = false

        override fun onPcm(samples: FloatArray, count: Int, sampleRate: Int, timeUs: Long) {
            // LibmpvSpotReader always decodes mono float PCM at SAMPLE_RATE.
            val samplesPerFrame = FRAME_SAMPLES
            var index = 0
            while (index < count) {
                val take = min(samplesPerFrame - frameCount, count - index)
                for (i in index until index + take) {
                    val sample = samples[i].toDouble()
                    sumSquares += sample * sample
                }
                frameCount += take
                index += take
                if (frameCount >= samplesPerFrame) {
                    frames.add(sqrt(sumSquares / frameCount).toFloat())
                    sumSquares = 0.0
                    frameCount = 0
                }
            }
        }

        override fun onSpotEnd() {
            if (frameCount > FRAME_SAMPLES / 2) {
                frames.add(sqrt(sumSquares / frameCount).toFloat())
            }
            spots.add(frames.toFloatArray())
            frames = ArrayList()
            sumSquares = 0.0
            frameCount = 0
        }
    }
}
