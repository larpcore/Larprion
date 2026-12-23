package com.orion.emu.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class DirectAudioSupportTest {

    private fun makeLayer(root: File, name: String, arm64ec: Boolean = true, pulseImports: String = ""): File {
        val layer = File(root, name)
        val wine = File(layer, "lib/wine")
        File(wine, "aarch64-unix").apply { mkdirs() }
        if (arm64ec) File(wine, "aarch64-windows").apply { mkdirs() }
        File(wine, "aarch64-unix/winepulse.so").writeText(pulseImports)
        return layer
    }

    @Test
    fun `version comparison handles unequal segment counts`() {
        assertTrue(DirectAudioSupport.compareVersions("1.4.1", "1.3.2") > 0)
        assertTrue(DirectAudioSupport.compareVersions("1.3.10", "1.3.2") > 0)
        assertEquals(0, DirectAudioSupport.compareVersions("1.4", "1.4.0"))
        assertTrue(DirectAudioSupport.compareVersions("1.2.2", "1.3") < 0)
    }

    @Test
    fun `selects wine11 vs wine11-systhread vs wine10 sets`() {
        val root = Files.createTempDirectory("da-sets").toFile()
        try {
            assertEquals("wine11", DirectAudioSupport.bundledSet(makeLayer(root, "proton-11-arm64ec", pulseImports = "NtCreateThread")))
            assertEquals("wine11-systhread", DirectAudioSupport.bundledSet(makeLayer(root, "Proton-11.0-cachyos-arm64ec-1", pulseImports = "PsCreateSystemThread")))
            assertEquals("wine10", DirectAudioSupport.bundledSet(makeLayer(root, "Proton-10.0-4-arm64ec-14")))
            assertNull(DirectAudioSupport.bundledSet(makeLayer(root, "wine-9.0-arm64ec")))
            assertNull(DirectAudioSupport.bundledSet(makeLayer(root, "Proton-11.0-x86_64", arm64ec = false)))
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `toggles BANNER_AUDIO_DIRECT_MIC in env string without disturbing unrelated keys`() {
        val base = "A=1 PULSE_LATENCY_MSEC=60"
        val enabled = DirectAudioSupport.withMicEnabled(base, true)
        assertTrue(DirectAudioSupport.isMicEnabledInEnv(enabled))
        assertTrue(enabled.contains("A=1"))
        assertTrue(enabled.contains("PULSE_LATENCY_MSEC=60"))

        val disabled = DirectAudioSupport.withMicEnabled(enabled, false)
        assertFalse(DirectAudioSupport.isMicEnabledInEnv(disabled))
        assertEquals(base, disabled)
    }
}
