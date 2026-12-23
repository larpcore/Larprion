package com.orion.emu.library

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AudioConfigTest {

    @Test
    fun `pulse and directaudio keys remain isolated in same env string`() {
        val start = "FOO=bar BANNER_AUDIO_DIRECT_MIC=1"
        val withPulse = audioConfigToEnv(
            start,
            AudioConfig(PRESET_LOW, perfMode = 1, adaptive = true, bufferFrames = 0, maxBufferFrames = 0, latencyMsec = 40),
            "pulseaudio",
        )
        val withBoth = audioConfigToEnv(
            withPulse,
            AudioConfig(PRESET_CUSTOM, perfMode = 1, adaptive = false, bufferFrames = 576, maxBufferFrames = 2048, latencyMsec = 16),
            "directaudio",
        )

        assertTrue(withBoth.contains("FOO=bar"))
        assertTrue(withBoth.contains("BANNER_AUDIO_DIRECT_MIC=1"))

        val pulse = audioConfigFromEnv(withBoth, "pulseaudio")
        assertEquals(PRESET_LOW, pulse.preset)
        assertEquals(40, pulse.latencyMsec)

        val direct = audioConfigFromEnv(withBoth, "directaudio")
        assertEquals(PRESET_CUSTOM, direct.preset)
        assertFalse(direct.adaptive)
        assertEquals(576, direct.bufferFrames)
        assertEquals(2048, direct.maxBufferFrames)
        assertEquals(16, direct.latencyMsec)
    }

    @Test
    fun `directaudio presets compute effective low latency buffer configs`() {
        val eff = effectiveConfigFor(AudioConfig(preset = PRESET_AUTO, perfMode = 0, adaptive = false, latencyMsec = 100), "directaudio")
        assertEquals(1, eff.perfMode)
        assertTrue(eff.adaptive)
        assertEquals(576, eff.bufferFrames)
        assertEquals(12, eff.latencyMsec)
    }

    @Test
    fun `microphone resolution honors game override then container then global`() {
        assertTrue(resolveMicrophoneEnabled(gameMic = "1", containerMic = "0", globalMic = false, mergedEnvVars = null))
        assertFalse(resolveMicrophoneEnabled(gameMic = "0", containerMic = "1", globalMic = true, mergedEnvVars = "BANNER_AUDIO_DIRECT_MIC=1"))
        assertTrue(resolveMicrophoneEnabled(gameMic = "", containerMic = "1", globalMic = false, mergedEnvVars = null))
        assertFalse(resolveMicrophoneEnabled(gameMic = "", containerMic = "0", globalMic = true, mergedEnvVars = null))
        assertTrue(resolveMicrophoneEnabled(gameMic = "", containerMic = "", globalMic = false, mergedEnvVars = "BANNER_AUDIO_DIRECT_MIC=1"))
        assertTrue(resolveMicrophoneEnabled(gameMic = "", containerMic = "", globalMic = true, mergedEnvVars = null))
        assertFalse(resolveMicrophoneEnabled(gameMic = "", containerMic = "", globalMic = false, mergedEnvVars = null))
    }
}
