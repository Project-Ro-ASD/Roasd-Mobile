package com.roasd.mobile.features.m11

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.roasd.mobile.features.bridge.FeatureBridge
import com.roasd.mobile.features.bridge.FeatureModuleIds
import com.roasd.mobile.features.bridge.optFloatOrNull
import com.roasd.mobile.features.bridge.sendJson
import com.roasd.mobile.features.bridge.toJsonObjectList
import com.roasd.mobile.features.ui.CleanActionButton
import com.roasd.mobile.features.ui.CleanCard
import com.roasd.mobile.features.ui.CleanStatusPill
import org.json.JSONArray
import org.json.JSONObject

data class FedoraSystemStats(
    val cpuPercent: Float = 0f,
    val ramUsedMb: Long = 0L,
    val ramTotalMb: Long = 16384L,
    val diskUsedGb: Float = 0f,
    val diskTotalGb: Float = 256f,
    val cpuTempC: Float? = null,
    val uptimeSecs: Long = 0L,
    val liveReceived: Boolean = false,
)

data class MacroDeckButton(
    val id: String,
    val label: String,
    val icon: String,
    val colorHex: String,
    val command: String,
    val row: Int,
    val col: Int,
)

private val DefaultShortcutButtons = listOf(
    MacroDeckButton("lock_screen", "Ekranı Kilitle", "lock", "#EF4444", "system:lock", 0, 0),
    MacroDeckButton("mute_mic", "Mikrofon Sustur", "mic_off", "#F97316", "media:mute_mic", 0, 1),
    MacroDeckButton("screenshot", "Ekran Görüntüsü", "screenshot", "#3B82F6", "system:screenshot", 0, 2),
    MacroDeckButton("play_pause", "Oynat / Duraklat", "play_pause", "#10B981", "media:play_pause", 1, 0),
    MacroDeckButton("terminal", "Terminal", "terminal", "#8B5CF6", "shortcut:Ctrl+Alt+t", 1, 1),
    MacroDeckButton("vol_up", "Ses +5%", "volume_up", "#06B6D4", "media:vol_up", 1, 2),
)

@Composable
fun MacroDeckMonitorScreen(
    bridge: FeatureBridge,
    modifier: Modifier = Modifier,
) {
    val haptics = LocalHapticFeedback.current

    var stats by remember { mutableStateOf(FedoraSystemStats()) }
    var buttons by remember { mutableStateOf(DefaultShortcutButtons) }
    var lastTriggered by remember { mutableStateOf<String?>(null) }
    var newLabel by remember { mutableStateOf("") }
    var newCommand by remember { mutableStateOf("") }

    LaunchedEffect(Unit) {
        bridge.sendJson(FeatureModuleIds.M11_MACRO_DECK_MONITOR, "macro_deck_layout") {
            put("buttons", JSONArray())
        }
    }

    LaunchedEffect(bridge) {
        bridge.incomingEvents.collect { env ->
            if (env.moduleId != FeatureModuleIds.M11_MACRO_DECK_MONITOR) return@collect
            val data = env.dataAsJsonObject()
            when (env.type) {
                "system_stats" -> {
                    stats = FedoraSystemStats(
                        cpuPercent = data.optDouble("cpu_percent", 0.0).toFloat(),
                        ramUsedMb = data.optLong("ram_used_mb", 0L),
                        ramTotalMb = data.optLong("ram_total_mb", 1L).coerceAtLeast(1L),
                        diskUsedGb = data.optDouble("disk_used_gb", 0.0).toFloat(),
                        diskTotalGb = data.optDouble("disk_total_gb", 1.0).toFloat().coerceAtLeast(1f),
                        cpuTempC = data.optFloatOrNull("cpu_temp_c"),
                        uptimeSecs = data.optLong("uptime_secs", 0L),
                        liveReceived = true,
                    )
                }
                "macro_deck_layout" -> {
                    val arr = data.optJSONArray("buttons") ?: JSONArray()
                    val parsed = arr.toJsonObjectList().map { obj ->
                        MacroDeckButton(
                            id = obj.optString("id"),
                            label = obj.optString("label"),
                            icon = obj.optString("icon", "•"),
                            colorHex = obj.optString("color", "#2563EB"),
                            command = obj.optString("command"),
                            row = obj.optInt("row", 0),
                            col = obj.optInt("col", 0),
                        )
                    }
                    if (parsed.isNotEmpty()) buttons = parsed
                }
            }
        }
    }

    fun triggerShortcut(btn: MacroDeckButton) {
        haptics.performHapticFeedback(HapticFeedbackType.LongPress)
        lastTriggered = btn.label
        bridge.sendJson(FeatureModuleIds.M11_MACRO_DECK_MONITOR, "macro_trigger") {
            put("macro_id", btn.id)
        }
    }

    fun syncLayout(updated: List<MacroDeckButton>) {
        buttons = updated
        val arr = JSONArray()
        updated.forEach { b ->
            arr.put(
                JSONObject().apply {
                    put("id", b.id)
                    put("label", b.label)
                    put("icon", b.icon)
                    put("color", b.colorHex)
                    put("command", b.command)
                    put("row", b.row)
                    put("col", b.col)
                },
            )
        }
        bridge.sendJson(FeatureModuleIds.M11_MACRO_DECK_MONITOR, "macro_deck_layout") {
            put("buttons", arr)
        }
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        CleanCard(
            title = "Sistem Durumu",
            subtitle = if (stats.liveReceived) {
                "Açık kalma süresi: ${formatUptime(stats.uptimeSecs)}"
            } else {
                "Bilgisayardan durum bilgisi bekleniyor"
            },
            trailing = {
                CleanStatusPill(
                    label = if (stats.liveReceived) "Canlı" else "Beklemede",
                    active = stats.liveReceived,
                )
            },
        ) {
            val ramRatio = (stats.ramUsedMb.toFloat() / stats.ramTotalMb.toFloat()).coerceIn(0f, 1f)
            val diskRatio = (stats.diskUsedGb / stats.diskTotalGb).coerceIn(0f, 1f)

            SystemMetricRow(
                label = "İşlemci",
                valueText = "${"%.0f".format(stats.cpuPercent)}%" +
                    (stats.cpuTempC?.let { " · ${"%.0f".format(it)}°C" } ?: ""),
                progress = (stats.cpuPercent / 100f).coerceIn(0f, 1f),
            )
            SystemMetricRow(
                label = "Bellek",
                valueText = "${"%.1f".format(stats.ramUsedMb / 1024f)} / ${"%.0f".format(stats.ramTotalMb / 1024f)} GB",
                progress = ramRatio,
            )
            SystemMetricRow(
                label = "Depolama",
                valueText = "${"%.0f".format(stats.diskUsedGb)} / ${"%.0f".format(stats.diskTotalGb)} GB",
                progress = diskRatio,
            )
        }

        CleanCard(
            title = "Hızlı Kısayollar",
            subtitle = lastTriggered?.let { "Son çalıştırılan: $it" } ?: "Tek dokunuşla bilgisayarda çalıştırın",
        ) {
            buttons.chunked(2).forEach { rowButtons ->
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    rowButtons.forEach { btn ->
                        Surface(
                            modifier = Modifier
                                .weight(1f)
                                .height(64.dp)
                                .clip(RoundedCornerShape(14.dp))
                                .clickable { triggerShortcut(btn) },
                            shape = RoundedCornerShape(14.dp),
                            color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f),
                            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.7f)),
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxSize()
                                    .padding(horizontal = 14.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                            ) {
                                Text(
                                    text = btn.label,
                                    style = MaterialTheme.typography.titleSmall,
                                    fontWeight = FontWeight.Medium,
                                    color = MaterialTheme.colorScheme.onSurface,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                    }
                    if (rowButtons.size == 1) {
                        Spacer(modifier = Modifier.weight(1f))
                    }
                }
            }
        }

        CleanCard(
            title = "Yeni Kısayol Ekle",
            subtitle = "Sık kullandığınız bir komutu kısayol olarak kaydedin",
        ) {
            OutlinedTextField(
                value = newLabel,
                onValueChange = { newLabel = it },
                modifier = Modifier.fillMaxWidth(),
                singleLine = true,
                label = { Text("Kısayol adı") },
            )
            OutlinedTextField(
                value = newCommand,
                onValueChange = { newCommand = it },
                modifier = Modifier.fillMaxWidth(),
                singleLine = true,
                label = { Text("Komut") },
            )
            CleanActionButton(
                label = "Ekle",
                modifier = Modifier.fillMaxWidth(),
                enabled = newLabel.isNotBlank() && newCommand.isNotBlank(),
                onClick = {
                    val idx = buttons.size
                    val next = MacroDeckButton(
                        id = "custom_${System.currentTimeMillis()}",
                        label = newLabel.trim(),
                        icon = newLabel.trim().take(2).uppercase(),
                        colorHex = "#2563EB",
                        command = newCommand.trim(),
                        row = idx / 2,
                        col = idx % 2,
                    )
                    syncLayout(buttons + next)
                    newLabel = ""
                    newCommand = ""
                },
            )
        }
    }
}

@Composable
private fun SystemMetricRow(label: String, valueText: String, progress: Float) {
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(
                text = label,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurface,
            )
            Text(
                text = valueText,
                style = MaterialTheme.typography.labelLarge,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        LinearProgressIndicator(
            progress = { progress },
            modifier = Modifier
                .fillMaxWidth()
                .height(6.dp)
                .clip(RoundedCornerShape(4.dp)),
        )
    }
}

private fun formatUptime(secs: Long): String {
    val hours = secs / 3600
    val mins = (secs % 3600) / 60
    return "${hours}s ${mins}dk"
}
