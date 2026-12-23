package com.orion.emu.library

import android.content.Context
import com.orion.emu.core.DirectAudioSupport
import java.io.File

/**
 * Shared audio tuning config (per-scope env + per-engine runtime SharedPreferences) ported from
 * Bannerlator cleanly without cross-engine or cross-game bleed.
 */
data class AudioConfig(
    val preset: String = PRESET_AUTO,
    val perfMode: Int = 1,          // 0=NONE, 1=LOW_LATENCY, 2=POWER_SAVING
    val adaptive: Boolean = true,
    val bufferFrames: Int = 0,      // 0 = auto
    val maxBufferFrames: Int = 0,   // 0 = device capacity
    val latencyMsec: Int = 100,     // guest winepulse buffer (Pulse) or DirectAudio target ms
)

const val PRESET_AUTO = "auto"
const val PRESET_LOW = "low"
const val PRESET_BALANCED = "balanced"
const val PRESET_STABLE = "stable"
const val PRESET_CUSTOM = "custom"
const val AUDIO_PREFS = "banner_audio"
const val DIRECT_DEFAULT_MS = 12
const val ANDROID_OUTPUT_MS = 21

val AUDIO_COG_KEYS = setOf("PRESET", "PERF", "ADAPTIVE", "LAT", "BF", "MBF")

data class AudioPreset(
    val id: String,
    val name: String,
    val badge: String?,
    val desc: String,
    val cfg: AudioConfig,
    val helpDetail: String,
)

val AUDIO_PRESETS = listOf(
    AudioPreset(
        PRESET_AUTO,
        "Auto / Smart",
        "Recommended",
        "Starts low-latency and grows the buffer only if it hears crackle.",
        AudioConfig(PRESET_AUTO, 1, true, 0, 0, 100),
        "Starts at a low delay and adds margin only when audio underruns occur. On DirectAudio this uses a 576-frame buffer (~33 ms total).",
    ),
    AudioPreset(
        PRESET_LOW,
        "Low latency",
        null,
        "Tightest sync; adapts if heavy scenes crackle.",
        AudioConfig(PRESET_LOW, 1, true, 0, 0, 40),
        "Tightest audio sync (~25 ms total on DirectAudio, one hardware burst) while keeping adaptive growth enabled.",
    ),
    AudioPreset(
        PRESET_BALANCED,
        "Balanced",
        null,
        "Calmer buffer with an adaptive safety net.",
        AudioConfig(PRESET_BALANCED, 2, true, 0, 0, 100),
        "Medium buffer margin for smoother playback during busy scenes or shader compilation.",
    ),
    AudioPreset(
        PRESET_STABLE,
        "Stable (no crackle)",
        null,
        "Largest safety margin for demanding games or slower phones.",
        AudioConfig(PRESET_STABLE, 0, true, 0, 0, 144),
        "Maximum crackle protection with higher audio delay (~83 ms total on DirectAudio).",
    ),
    AudioPreset(
        PRESET_CUSTOM,
        "Custom",
        "Fine-tune",
        "Set every buffer and mode knob yourself.",
        AudioConfig(PRESET_CUSTOM, 1, true, 0, 0, 100),
        "Unlocks manual control over output mode, adaptive growth, latency target, and sink frame buffers.",
    ),
)

fun audioEngTag(driverId: String): String = when (driverId) {
    "alsa" -> "ALSA"
    "directaudio" -> "DIRECT"
    else -> "PULSE"
}

fun audioPrefsName(driverId: String): String = when (driverId) {
    "alsa" -> "${AUDIO_PREFS}_alsa"
    "directaudio" -> "${AUDIO_PREFS}_directaudio"
    else -> "${AUDIO_PREFS}_pulseaudio"
}

fun audioNoneDefault(driverId: String): Boolean = driverId == "alsa" || driverId == "directaudio"

fun defaultPresetFor(driverId: String): String = if (driverId == "alsa") PRESET_STABLE else PRESET_AUTO

fun defaultLatencyMsec(driverId: String): Int = if (driverId == "directaudio") DIRECT_DEFAULT_MS else 100

fun latencyIsDirectBuffer(driverId: String): Boolean = driverId == "directaudio"

fun directPresetConfig(preset: String): AudioConfig = when (preset) {
    PRESET_LOW -> AudioConfig(PRESET_LOW, 1, true, 192, 0, 4)
    PRESET_AUTO -> AudioConfig(PRESET_AUTO, 1, true, 576, 0, 12)
    PRESET_BALANCED -> AudioConfig(PRESET_BALANCED, 1, true, 1248, 0, 26)
    else -> AudioConfig(PRESET_STABLE, 1, true, 3000, 0, 63)
}

fun effectiveConfigFor(cfg: AudioConfig, driverId: String): AudioConfig = when {
    cfg.preset == PRESET_CUSTOM -> cfg
    driverId == "directaudio" -> directPresetConfig(cfg.preset)
    else -> cfg
}

fun audioPresetLabel(presetId: String): String =
    AUDIO_PRESETS.firstOrNull { it.id == presetId }?.name ?: presetId

fun audioConfigToEnv(existingEnv: String, c: AudioConfig, driverId: String): String {
    val pfx = "BANNER_AUDIO_${audioEngTag(driverId)}_"
    val owned = AUDIO_COG_KEYS.map { "$pfx$it=" }
    val keep = existingEnv.split(" ").filter { t -> t.isNotBlank() && owned.none { t.startsWith(it) } }
    val add = mutableListOf(
        "${pfx}PRESET=${c.preset}",
        "${pfx}PERF=${c.perfMode}",
        "${pfx}ADAPTIVE=${if (c.adaptive) 1 else 0}",
        "${pfx}LAT=${c.latencyMsec}",
    )
    if (c.bufferFrames > 0) add.add("${pfx}BF=${c.bufferFrames}")
    if (c.maxBufferFrames > 0) add.add("${pfx}MBF=${c.maxBufferFrames}")
    return (keep + add).joinToString(" ")
}

fun clearAudioConfigFromEnv(existingEnv: String, driverId: String): String {
    val pfx = "BANNER_AUDIO_${audioEngTag(driverId)}_"
    val owned = AUDIO_COG_KEYS.map { "$pfx$it=" }
    return existingEnv.split(" ").filter { t -> t.isNotBlank() && owned.none { t.startsWith(it) } }.joinToString(" ")
}

fun hasAudioConfigInEnv(env: String, driverId: String): Boolean {
    val pfx = "BANNER_AUDIO_${audioEngTag(driverId)}_"
    val owned = AUDIO_COG_KEYS.map { "$pfx$it=" }
    return env.split(" ").any { t -> owned.any { t.startsWith(it) } }
}

fun audioConfigFromEnv(env: String, driverId: String = ""): AudioConfig {
    val m = env.split(" ").filter { it.contains("=") }.associate {
        val i = it.indexOf('=')
        it.substring(0, i) to it.substring(i + 1)
    }
    val pfx = "BANNER_AUDIO_${audioEngTag(driverId)}_"
    val defPerf = if (audioNoneDefault(driverId)) 0 else 1
    val defPreset = defaultPresetFor(driverId)
    return AudioConfig(
        preset = m["${pfx}PRESET"] ?: defPreset,
        perfMode = m["${pfx}PERF"]?.toIntOrNull() ?: defPerf,
        adaptive = (m["${pfx}ADAPTIVE"]?.toIntOrNull() ?: 1) != 0,
        bufferFrames = m["${pfx}BF"]?.toIntOrNull() ?: 0,
        maxBufferFrames = m["${pfx}MBF"]?.toIntOrNull() ?: 0,
        latencyMsec = m["${pfx}LAT"]?.toIntOrNull() ?: defaultLatencyMsec(driverId),
    )
}

fun loadAudioConfig(ctx: Context, driverId: String): AudioConfig {
    val p = ctx.getSharedPreferences(audioPrefsName(driverId), Context.MODE_PRIVATE)
    val defPerf = if (audioNoneDefault(driverId)) 0 else 1
    val defPreset = defaultPresetFor(driverId)
    return AudioConfig(
        preset = p.getString("preset", defPreset) ?: defPreset,
        perfMode = p.getInt("perf_mode", defPerf),
        adaptive = p.getBoolean("adaptive", true),
        bufferFrames = p.getInt("buffer_frames", 0),
        maxBufferFrames = p.getInt("max_buffer_frames", 0),
        latencyMsec = p.getInt("latency_msec", defaultLatencyMsec(driverId)),
    )
}

fun saveAudioConfig(ctx: Context, driverId: String, c: AudioConfig) {
    ctx.getSharedPreferences(audioPrefsName(driverId), Context.MODE_PRIVATE).edit()
        .putString("preset", c.preset)
        .putInt("perf_mode", c.perfMode)
        .putBoolean("adaptive", c.adaptive)
        .putInt("buffer_frames", c.bufferFrames)
        .putInt("max_buffer_frames", c.maxBufferFrames)
        .putInt("latency_msec", c.latencyMsec)
        .apply()
}

/**
 * Resolves effective microphone capture for a game session:
 * explicit per-game choice ("1"/"0") > explicit container choice ("1"/"0") >
 * BANNER_AUDIO_DIRECT_MIC=1 env flag > global Orion "microphone_for_games" preference.
 */
fun resolveMicrophoneEnabled(
    gameMic: String?,
    containerMic: String?,
    globalMic: Boolean,
    mergedEnvVars: String?,
): Boolean = when {
    gameMic == "1" -> true
    gameMic == "0" -> false
    containerMic == "1" -> true
    containerMic == "0" -> false
    DirectAudioSupport.isMicEnabledInEnv(mergedEnvVars) -> true
    else -> globalMic
}

/** Seeds runtime prefs (`banner_audio_<engine>`) from the resolved launch env. */
fun seedAudioPrefsFromEnv(context: Context, driverId: String, envStr: String) {
    saveAudioConfig(context, driverId, audioConfigFromEnv(envStr, driverId))
}

/** Resolves runtime DirectAudio environment variables from saved prefs and prepares runtime mailbox path. */
fun buildDirectAudioLaunchEnv(context: Context, runtimeFile: File): Map<String, String> {
    val saved = loadAudioConfig(context, "directaudio")
    val resolved = effectiveConfigFor(saved, "directaudio")
    val perf = if (resolved.perfMode == 2) 1 else resolved.perfMode
    val out = LinkedHashMap<String, String>()
    out["BANNER_AUDIO_DIRECT_PERF"] = perf.toString()
    out["BANNER_AUDIO_DIRECT_ADAPTIVE"] = if (resolved.adaptive) "1" else "0"
    if (resolved.bufferFrames > 0) {
        out["BANNER_AUDIO_DIRECT_BF"] = resolved.bufferFrames.toString()
    } else if (resolved.latencyMsec > 0) {
        out["BANNER_AUDIO_DIRECT_MS"] = resolved.latencyMsec.toString()
    }
    if (resolved.maxBufferFrames > 0) {
        out["BANNER_AUDIO_DIRECT_MBF"] = resolved.maxBufferFrames.toString()
    }
    runtimeFile.delete()
    out["BANNER_AUDIO_DIRECT_RUNTIME"] = runtimeFile.absolutePath
    return out
}
