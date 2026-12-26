package com.nuvio.app.features.player.desktop

import com.nuvio.app.features.player.AUDIO_AMPLIFICATION_MAX_DB
import com.nuvio.app.features.player.AUDIO_AMPLIFICATION_MIN_DB
import com.nuvio.app.features.player.AUDIO_DELAY_MAX_MS
import com.nuvio.app.features.player.AUDIO_DELAY_MIN_MS
import com.nuvio.app.features.player.CENTER_MIX_LEVEL_MAX_DB
import com.nuvio.app.features.player.CENTER_MIX_LEVEL_MIN_DB
import com.nuvio.app.features.player.NightMode
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

private val failNativeCreateForAudioSettings: NativePlayerCreate =
    { _, _, _, _, _, _, _, _, _, _, _, _, _ ->
        error("native create must not run in audio settings tests")
    }

class NativePlayerControllerAudioSettingsTest {
    @Test
    fun audioSettingsClampAndRemainPendingWithoutANativeHandle() {
        val controller = NativePlayerController(
            host = NativePlayerHost(),
            nativeCreate = failNativeCreateForAudioSettings,
            nativeDispose = {},
        )

        assertTrue(controller.supportsAudioAmplification)
        assertTrue(controller.supportsAudioDelay)
        assertTrue(controller.supportsNightMode)
        assertFalse(controller.isCenterMixActive())

        controller.setAudioDelayMs(AUDIO_DELAY_MAX_MS + 5_000)
        controller.setAudioAmplificationDb(AUDIO_AMPLIFICATION_MAX_DB + 3)
        controller.setCenterMixLevelDb(CENTER_MIX_LEVEL_MIN_DB - 2)
        controller.setNightMode(NightMode.MEDIUM)

        assertEquals(AUDIO_DELAY_MAX_MS, controller.pendingAudioFieldForTest("pendingAudioDelayMs"))
        assertEquals(AUDIO_AMPLIFICATION_MAX_DB, controller.pendingAudioFieldForTest("pendingAudioAmplificationDb"))
        assertEquals(CENTER_MIX_LEVEL_MIN_DB, controller.pendingAudioFieldForTest("pendingCenterMixLevelDb"))
        assertEquals(NightMode.MEDIUM, controller.pendingAudioFieldForTest("pendingNightMode"))

        controller.setAudioDelayMs(AUDIO_DELAY_MIN_MS - 50)
        controller.setAudioAmplificationDb(AUDIO_AMPLIFICATION_MIN_DB - 2)
        controller.setCenterMixLevelDb(CENTER_MIX_LEVEL_MAX_DB + 4)

        assertEquals(AUDIO_DELAY_MIN_MS, controller.pendingAudioFieldForTest("pendingAudioDelayMs"))
        assertEquals(AUDIO_AMPLIFICATION_MIN_DB, controller.pendingAudioFieldForTest("pendingAudioAmplificationDb"))
        assertEquals(CENTER_MIX_LEVEL_MAX_DB, controller.pendingAudioFieldForTest("pendingCenterMixLevelDb"))
    }

    @Test
    fun audioSettingsForwardToNativeBridgeWithoutAHandleCrash() {
        val controller = NativePlayerController(
            host = NativePlayerHost(),
            nativeCreate = failNativeCreateForAudioSettings,
            nativeDispose = {},
        )
        controller.setNativeHandleForTest(9_912_233L)

        controller.setAudioDelayMs(120)
        controller.setAudioAmplificationDb(7)
        controller.setCenterMixLevelDb(12)
        controller.setNightMode(NightMode.STRONG)

        assertFalse(controller.isCenterMixActive())
        assertEquals(120, controller.pendingAudioFieldForTest("pendingAudioDelayMs"))
        assertEquals(7, controller.pendingAudioFieldForTest("pendingAudioAmplificationDb"))
        assertEquals(12, controller.pendingAudioFieldForTest("pendingCenterMixLevelDb"))
        assertEquals(NightMode.STRONG, controller.pendingAudioFieldForTest("pendingNightMode"))
    }
}

private fun NativePlayerController.pendingAudioFieldForTest(name: String): Any? =
    javaClass.getDeclaredField(name).let { field ->
        field.isAccessible = true
        field.get(this)
    }

private fun NativePlayerController.setNativeHandleForTest(value: Long) {
    javaClass.getDeclaredField("handle").also { field ->
        field.isAccessible = true
        field.setLong(this, value)
    }
}
