package com.orion.emu.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.unit.dp
import com.orion.emu.i18n.Text
import com.orion.emu.library.ANDROID_OUTPUT_MS
import com.orion.emu.library.AUDIO_PRESETS
import com.orion.emu.library.AudioConfig
import com.orion.emu.library.AudioPreset
import com.orion.emu.library.PRESET_CUSTOM
import com.orion.emu.library.effectiveConfigFor
import com.orion.emu.library.latencyIsDirectBuffer
import kotlin.math.roundToInt

/**
 * Glass dialog for per-scope, per-engine audio latency and buffer tuning (Auto / Low latency /
 * Balanced / Stable / Custom presets plus AAudio performance mode, adaptive growth, and buffers).
 */
@Composable
fun AudioSettingsDialog(
    initial: AudioConfig,
    driverId: String,
    driverLabel: String,
    scopeLabel: String,
    canReset: Boolean,
    onReset: () -> Unit,
    onDismiss: () -> Unit,
    onSave: (AudioConfig) -> Unit,
) {
    var cfg by remember { mutableStateOf(initial) }
    val custom = cfg.preset == PRESET_CUSTOM
    val directBuffer = latencyIsDirectBuffer(driverId)
    val shown = effectiveConfigFor(cfg, driverId)
    var helpPreset by remember { mutableStateOf<AudioPreset?>(null) }

    helpPreset?.let { preset ->
        GlassDialog(
            preset.name,
            { helpPreset = null },
            actions = { ButtonRow { AccentButton("OK") { helpPreset = null } } },
        ) {
            Text(preset.helpDetail, Modifier.padding(horizontal = 8.dp, vertical = 4.dp), color = InkSoft)
        }
        return
    }

    GlassDialog(
        "Audio tuning",
        onDismiss,
        actions = {
            ButtonRow {
                if (canReset) GlassButton("Use container's", tint = Danger, onClick = onReset)
                GlassButton("Cancel", onClick = onDismiss)
                AccentButton("Save") { onSave(cfg) }
            }
        },
    ) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(scopeLabel, color = InkSoft, style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
            Chip(driverLabel, strong = true)
        }
        Spacer(Modifier.height(8.dp))

        AUDIO_PRESETS.forEach { preset ->
            val selected = cfg.preset == preset.id
            val badgeText = preset.badge?.let { " · $it" }.orEmpty()
            SettingRow(
                preset.name + badgeText,
                Modifier.padStart(selected),
                detail = preset.desc,
                onClick = {
                    cfg = if (directBuffer) preset.cfg.copy(latencyMsec = cfg.latencyMsec) else preset.cfg
                },
                trailing = {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        RoundButton(Icons.About, "Details", size = 28.dp, tint = InkSoft) { helpPreset = preset }
                        Spacer(Modifier.width(6.dp))
                        Tick(selected)
                    }
                },
            )
        }

        Spacer(Modifier.height(10.dp))
        Text(
            if (custom) "FINE-TUNE" else "FINE-TUNE (CHOOSE CUSTOM TO EDIT)",
            Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
            color = InkFaint,
            style = MaterialTheme.typography.labelMedium,
        )

        Column(Modifier.fillMaxWidth().alpha(if (custom) 1f else 0.55f)) {
            val perfChoices = if (directBuffer) listOf(0 to "None", 1 to "Low latency")
            else listOf(0 to "None", 1 to "Low latency", 2 to "Power")
            val perfIndex = perfChoices.indexOfFirst { it.first == shown.perfMode }.coerceAtLeast(0)

            Column(Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 6.dp)) {
                Text("Output mode", color = Ink, style = MaterialTheme.typography.bodyLarge)
                Spacer(Modifier.height(6.dp))
                Segmented(perfChoices.map { it.second }, perfIndex, Modifier.fillMaxWidth()) { idx ->
                    if (custom) cfg = cfg.copy(perfMode = perfChoices[idx].first)
                }
            }

            SettingRow(
                "Adaptive buffer",
                detail = "Grows buffer automatically only if audio underruns occur",
                onClick = if (custom) ({ cfg = cfg.copy(adaptive = !shown.adaptive) }) else null,
                trailing = {
                    Toggle(shown.adaptive) { next ->
                        if (custom) cfg = cfg.copy(adaptive = next)
                    }
                },
            )

            val latRange = if (directBuffer) 4f..120f else 20f..200f
            val latLabel = if (directBuffer) "Audio buffer" else "Guest buffer (winepulse)"
            val latValue = if (directBuffer) "${shown.latencyMsec} ms (~${shown.latencyMsec + ANDROID_OUTPUT_MS} ms total)"
            else "${shown.latencyMsec} ms"
            Column(Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 6.dp)) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text(latLabel, color = Ink, style = MaterialTheme.typography.bodyLarge, modifier = Modifier.weight(1f))
                    Text(latValue, color = InkSoft, style = MaterialTheme.typography.bodySmall)
                }
                GlassSlider(
                    value = shown.latencyMsec.toFloat().coerceIn(latRange.start, latRange.endInclusive),
                    onChange = { raw ->
                        if (custom) {
                            val snapped = if (directBuffer) (raw / 4f).roundToInt() * 4 else (raw / 10f).roundToInt() * 10
                            cfg = cfg.copy(latencyMsec = snapped.coerceIn(latRange.start.toInt(), latRange.endInclusive.toInt()))
                        }
                    },
                    range = latRange,
                )
            }

            FrameStepperRow(
                title = "Initial sink buffer",
                valueLabel = if (shown.bufferFrames > 0) "${shown.bufferFrames} frames" else "Auto",
                enabled = custom,
                onMinus = { cfg = cfg.copy(bufferFrames = (cfg.bufferFrames - 256).coerceAtLeast(0)) },
                onPlus = { cfg = cfg.copy(bufferFrames = (cfg.bufferFrames + 256).coerceAtLeast(0)) },
            )

            FrameStepperRow(
                title = "Max sink buffer",
                valueLabel = if (shown.maxBufferFrames > 0) "${shown.maxBufferFrames} frames" else "Device max",
                enabled = custom,
                onMinus = { cfg = cfg.copy(maxBufferFrames = (cfg.maxBufferFrames - 256).coerceAtLeast(0)) },
                onPlus = { cfg = cfg.copy(maxBufferFrames = (cfg.maxBufferFrames + 256).coerceAtLeast(0)) },
            )
        }
    }
}

@Composable
private fun FrameStepperRow(
    title: String,
    valueLabel: String,
    enabled: Boolean,
    onMinus: () -> Unit,
    onPlus: () -> Unit,
) {
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Column(Modifier.weight(1f)) {
            Text(title, color = Ink, style = MaterialTheme.typography.bodyLarge)
            Text(valueLabel, color = InkSoft, style = MaterialTheme.typography.bodySmall)
        }
        RoundButton(Icons.Minus, "Decrease", size = 32.dp, onClick = { if (enabled) onMinus() })
        RoundButton(Icons.Plus, "Increase", size = 32.dp, onClick = { if (enabled) onPlus() })
    }
}
