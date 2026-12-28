package com.nuvio.app.features.player

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class DesktopAudioSourceSyncTest {
    private fun pseudoNoise(length: Int, seed: Long): FloatArray {
        var state = seed
        return FloatArray(length) {
            state = state * 6364136223846793005L + 1442695040888963407L
            ((state ushr 33).toInt() / 2_147_483_648.0f)
        }
    }

    private fun targetWithShift(
        reference: FloatArray,
        lagFrames: Int,
        marginFrames: Int = AUTO_SYNC_MARGIN_FRAMES,
    ): FloatArray {
        val target = pseudoNoise(reference.size + 2 * marginFrames, seed = 99L)
        val start = marginFrames + lagFrames
        for (i in reference.indices) target[start + i] = reference[i]
        return target
    }

    @Test
    fun pointEstimateFindsLargePositiveAndNegativeLag() {
        val reference = pseudoNoise(140, seed = 7L)

        assertEquals(380, estimateAutoSyncPointLagFrames(reference, targetWithShift(reference, 380)))
        assertEquals(-380, estimateAutoSyncPointLagFrames(reference, targetWithShift(reference, -380)))
    }

    @Test
    fun pointEstimateRejectsPeakAtSearchBoundary() {
        val reference = pseudoNoise(140, seed = 11L)

        // A peak exactly at +20 s could be even later: it must not be trusted.
        assertNull(estimateAutoSyncPointLagFrames(reference, targetWithShift(reference, 400)))
        assertNull(estimateAutoSyncPointLagFrames(reference, targetWithShift(reference, -400)))
    }

    @Test
    fun pointEstimateRejectsUnrelatedAudio() {
        val reference = pseudoNoise(140, seed = 13L)
        val unrelated = pseudoNoise(140 + 2 * AUTO_SYNC_MARGIN_FRAMES, seed = 17L)

        assertNull(estimateAutoSyncPointLagFrames(reference, unrelated))
    }

    @Test
    fun pointEstimateRejectsTooShortTargetChunk() {
        val reference = pseudoNoise(140, seed = 19L)
        val truncated = pseudoNoise(140 + AUTO_SYNC_MARGIN_FRAMES, seed = 23L)

        assertNull(estimateAutoSyncPointLagFrames(reference, truncated))
    }

    @Test
    fun combiningPointLagsRequiresAtLeastTwoValidEstimates() {
        assertNull(combineAutoSyncPointLags(listOf(null, null, 120)))
        assertNull(combineAutoSyncPointLags(listOf(120, null, null)))

        assertEquals(105, combineAutoSyncPointLags(listOf(null, 100, 110)))
        assertEquals(100, combineAutoSyncPointLags(listOf(105, 95, 100)))
    }

    @Test
    fun combiningPointLagsRejectsDisagreementOverOneSecond() {
        // Two points agree, the third differs: frame-rate or edit mismatch, apply nothing.
        assertNull(combineAutoSyncPointLags(listOf(100, 100, 180)))
        assertNull(combineAutoSyncPointLags(listOf(100, 135)))
        assertNull(combineAutoSyncPointLags(listOf(-100, 40, 40)))

        assertEquals(110, combineAutoSyncPointLags(listOf(100, 120)))
        assertNull(combineAutoSyncPointLags(listOf(100, 120, 140)))
    }

    @Test
    fun positiveLagMeansNegativeAudioDelay() {
        assertEquals(-10_000, autoSyncDelayMs(200))
        assertEquals(10_000, autoSyncDelayMs(-200))
        assertEquals(0, autoSyncDelayMs(0))
    }

    @Test
    fun referenceSpotsKeepReferenceAndTargetWindowsInsideTheFile() {
        for (durationMs in listOf(90_000L, 120_000L, 1_800_000L, 7_200_000L)) {
            val starts = autoSyncReferenceSpotStarts(durationMs)
            assertEquals(3, starts.size, "duration=$durationMs")
            assertEquals(starts.sorted(), starts)
            for (start in starts) {
                assertTrue(start >= AUTO_SYNC_MAX_LAG_MS, "start=$start duration=$durationMs")
                val targetStart = start - AUTO_SYNC_MAX_LAG_MS
                assertTrue(targetStart >= 0L)
                assertTrue(targetStart + AUTO_SYNC_TARGET_SPOT_MS <= durationMs)
                assertTrue(start + AUTO_SYNC_REFERENCE_SPOT_MS <= durationMs)
            }
        }
        assertTrue(autoSyncReferenceSpotStarts(70_000L).isEmpty())
        assertTrue(autoSyncReferenceSpotStarts(0L).isEmpty())
    }

    @Test
    fun referenceSpotGapIsConsistentAcrossTheThreePoints() {
        val starts = autoSyncReferenceSpotStarts(7_200_000L)
        val gaps = starts.zipWithNext { first, second -> second - first }

        assertTrue(gaps.first() > 600_000L)
        assertTrue(gaps.last() > 600_000L)
    }
}
