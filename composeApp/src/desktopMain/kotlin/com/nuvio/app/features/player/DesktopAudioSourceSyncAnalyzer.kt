package com.nuvio.app.features.player

import com.nuvio.app.features.audiosync.AudioSyncSpotRequest
import com.nuvio.app.features.audiosync.AudioSyncSpotSink
import com.nuvio.app.features.audiosync.LibmpvSpotReader
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.math.abs
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

internal const val AUTO_SYNC_FRAME_MS = 50
internal const val AUTO_SYNC_MAX_LAG_MS = 20_000L
internal const val AUTO_SYNC_REFERENCE_SPOT_MS = 7_000L
internal const val AUTO_SYNC_TARGET_SPOT_MS = AUTO_SYNC_REFERENCE_SPOT_MS + 2 * AUTO_SYNC_MAX_LAG_MS
internal const val AUTO_SYNC_MARGIN_FRAMES = (AUTO_SYNC_MAX_LAG_MS / AUTO_SYNC_FRAME_MS).toInt()
private const val AUTO_SYNC_AGREEMENT_MS = 1_000L
private const val AUTO_SYNC_AGREEMENT_FRAMES = (AUTO_SYNC_AGREEMENT_MS / AUTO_SYNC_FRAME_MS).toInt()
private val AUTO_SYNC_POINT_FRACTIONS = doubleArrayOf(0.15, 0.5, 0.85)
private const val MIN_CONFIDENCE = 0.35f
private const val MIN_PROMINENCE = 0.12f
private const val EXCLUSION_FRAMES = (1_000L / AUTO_SYNC_FRAME_MS).toInt()

/**
 * Estimates the offset between two audio tracks by decoding spots from both URLs with libmpv and
 * cross-correlating their loudness envelopes (speech/music rhythm, language independent). Works
 * on desktop where libmpv is already loaded for playback.
 *
 * Each reference spot is compared with a much longer target chunk (20 seconds extra on both
 * sides), so an offset of up to ±20 seconds is still found. The estimate is computed separately
 * at three points of the film; when those disagree (frame-rate or edit difference between the
 * releases) no single delay is applied.
 */
internal object DesktopAudioSourceSyncAnalyzer : AudioSourceSyncAnalyzer {
    private const val SAMPLE_RATE = 16_000
    private const val FRAME_MS = AUTO_SYNC_FRAME_MS
    private const val FRAME_SAMPLES = SAMPLE_RATE * FRAME_MS / 1000
    private const val MIN_DURATION_MS = 90_000L
    private const val MIN_OFFSET_MS = 60L

    override suspend fun analyzeAlignment(
        referenceUrl: String,
        referenceHeaders: Map<String, String>,
        targetUrl: String,
        targetHeaders: Map<String, String>,
        durationMs: Long,
        referenceLanguage: String?,
        targetLanguage: String?,
        timeoutMs: Long,
    ): AudioSourceSyncOutcome = withContext(Dispatchers.IO) {
        if (durationMs < MIN_DURATION_MS) return@withContext AudioSourceSyncOutcome.Unreliable
        val referenceStarts = autoSyncReferenceSpotStarts(durationMs)
        if (referenceStarts.size < 2) return@withContext AudioSourceSyncOutcome.Unreliable
        val deadlineNanos = if (timeoutMs > 0L) {
            System.nanoTime() + timeoutMs * 1_000_000L
        } else {
            Long.MAX_VALUE
        }

        val pointLags = ArrayList<Int?>(referenceStarts.size)
        for (referenceStart in referenceStarts) {
            if (System.nanoTime() >= deadlineNanos) return@withContext AudioSourceSyncOutcome.Unreliable
            val reference = sampleSpot(
                url = referenceUrl,
                headers = referenceHeaders,
                startMs = referenceStart,
                spotMs = AUTO_SYNC_REFERENCE_SPOT_MS,
                language = referenceLanguage,
                deadlineNanos = deadlineNanos,
            )
            if (reference == null) {
                pointLags.add(null)
                continue
            }
            if (System.nanoTime() >= deadlineNanos) return@withContext AudioSourceSyncOutcome.Unreliable
            val target = sampleSpot(
                url = targetUrl,
                headers = targetHeaders,
                startMs = referenceStart - AUTO_SYNC_MAX_LAG_MS,
                spotMs = AUTO_SYNC_TARGET_SPOT_MS,
                language = targetLanguage,
                deadlineNanos = deadlineNanos,
            )
            pointLags.add(
                target?.let { estimateAutoSyncPointLagFrames(reference, it) },
            )
        }
        val lagFrames = combineAutoSyncPointLags(pointLags)
            ?: return@withContext AudioSourceSyncOutcome.Unreliable
        val delayMs = autoSyncDelayMs(lagFrames)
        // A small true offset is a valid match too: 0 means the tracks already line up.
        if (abs(delayMs.toLong()) < MIN_OFFSET_MS) {
            AudioSourceSyncOutcome.Matched(0)
        } else {
            AudioSourceSyncOutcome.Matched(delayMs)
        }
    }

    private fun sampleSpot(
        url: String,
        headers: Map<String, String>,
        startMs: Long,
        spotMs: Long,
        language: String?,
        deadlineNanos: Long,
    ): FloatArray? {
        if (startMs < 0L || spotMs <= 0L) return null
        if (System.nanoTime() >= deadlineNanos) return null
        val collector = EnvelopeCollector(deadlineNanos)
        val request = AudioSyncSpotRequest(
            url = url,
            headers = headers,
            spotsMs = listOf(startMs),
            spotMs = spotMs,
            targetBytes = 1_000_000_000L,
            maxBytes = 1_000_000_000L,
            minSpotMs = spotMs,
            audioLanguage = language?.trim()?.takeUnless { it.isBlank() || it.equals("und", ignoreCase = true) },
        )
        val result = LibmpvSpotReader.read(request, collector)
        if (result.sampled <= 0) return null
        return collector.spots.firstOrNull()
    }

    private class EnvelopeCollector(
        private val deadlineNanos: Long,
    ) : AudioSyncSpotSink {
        val spots = ArrayList<FloatArray>()
        private var frames = ArrayList<Float>()
        private var sumSquares = 0.0
        private var frameCount = 0

        override fun isCancelled(): Boolean = System.nanoTime() >= deadlineNanos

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

/** Reference start positions (ms) of the three comparison points over a file of [durationMs]. */
internal fun autoSyncReferenceSpotStarts(durationMs: Long): List<Long> {
    if (durationMs < 90_000L) return emptyList()
    val first = AUTO_SYNC_MAX_LAG_MS
    val last = durationMs - (AUTO_SYNC_REFERENCE_SPOT_MS + AUTO_SYNC_MAX_LAG_MS)
    if (last < first) return emptyList()
    val span = last - first
    return AUTO_SYNC_POINT_FRACTIONS
        .map { fraction -> first + (span * fraction).toLong() }
        .distinct()
}

/**
 * Best lag (in frames) of [reference] inside the longer [target] chunk. [target] starts
 * [marginFrames] before the reference position, so target index `marginFrames + i + lag` matches
 * reference index `i`. Returns null when the peak is at the edge of the search range, too weak, or
 * not distinct enough from the second-best lag.
 */
internal fun estimateAutoSyncPointLagFrames(
    reference: FloatArray,
    target: FloatArray,
    marginFrames: Int = AUTO_SYNC_MARGIN_FRAMES,
    maxLagFrames: Int = AUTO_SYNC_MARGIN_FRAMES,
): Int? {
    val length = reference.size
    if (length < 20 || marginFrames < 0 || maxLagFrames < 0) return null
    if (maxLagFrames > marginFrames) return null
    if (target.size < length + 2 * marginFrames) return null

    var referenceMean = 0.0
    for (value in reference) referenceMean += value
    referenceMean /= length
    var referenceVariance = 0.0
    for (value in reference) {
        val diff = value - referenceMean
        referenceVariance += diff * diff
    }
    if (referenceVariance < 1e-9) return null

    val lagCount = maxLagFrames * 2 + 1
    val scores = FloatArray(lagCount) { Float.NEGATIVE_INFINITY }
    for (lagIndex in 0 until lagCount) {
        val lag = lagIndex - maxLagFrames
        val targetStart = marginFrames + lag
        if (targetStart < 0 || targetStart + length > target.size) continue
        var targetMean = 0.0
        for (i in 0 until length) targetMean += target[targetStart + i]
        targetMean /= length
        var targetVariance = 0.0
        var covariance = 0.0
        for (i in 0 until length) {
            val targetDiff = target[targetStart + i] - targetMean
            targetVariance += targetDiff * targetDiff
            covariance += (reference[i] - referenceMean) * targetDiff
        }
        if (targetVariance < 1e-9) continue
        val correlation = covariance / sqrt(referenceVariance * targetVariance)
        scores[lagIndex] = correlation.toFloat()
    }

    var bestIndex = -1
    var bestScore = Float.NEGATIVE_INFINITY
    for (index in scores.indices) {
        if (scores[index] > bestScore) {
            bestScore = scores[index]
            bestIndex = index
        }
    }
    if (bestIndex < 0 || bestScore < MIN_CONFIDENCE) return null
    // A peak at either edge may really be even further outside the ±20 s search range.
    if (bestIndex == 0 || bestIndex == lagCount - 1) return null

    var secondScore = Float.NEGATIVE_INFINITY
    for (index in scores.indices) {
        if (abs(index - bestIndex) <= EXCLUSION_FRAMES) continue
        if (scores[index] > secondScore) secondScore = scores[index]
    }
    if (
        secondScore > Float.NEGATIVE_INFINITY &&
        bestScore - secondScore < MIN_PROMINENCE
    ) return null

    return bestIndex - maxLagFrames
}

/**
 * mpv audio-delay in milliseconds for a positive [lagFrames]: positive lag means the picked
 * audio happens later than the video audio, so it must be played earlier (negative delay).
 */
internal fun autoSyncDelayMs(lagFrames: Int): Int = -(lagFrames * AUTO_SYNC_FRAME_MS)

/**
 * Combines the three point estimates. At least two valid estimates are required, and all valid
 * ones must agree within ~1 second; otherwise the releases differ (FPS/edit mismatch) and no
 * single delay can line them up. Returns the median lag in frames.
 */
internal fun combineAutoSyncPointLags(lagsFrames: List<Int?>): Int? {
    val valid = lagsFrames.filterNotNull().sorted()
    if (valid.size < 2) return null
    if (valid.last() - valid.first() > AUTO_SYNC_AGREEMENT_FRAMES) return null
    val middle = valid.size / 2
    return if (valid.size % 2 == 1) {
        valid[middle]
    } else {
        ((valid[middle - 1] + valid[middle]) / 2.0).roundToInt()
    }
}
