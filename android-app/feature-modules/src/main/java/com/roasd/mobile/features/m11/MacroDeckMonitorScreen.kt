package com.roasd.mobile.features.m11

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
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.roasd.mobile.features.bridge.FeatureBridge
import com.roasd.mobile.features.bridge.FeatureModuleIds
import com.roasd.mobile.features.bridge.optFloatOrNull
import com.roasd.mobile.features.bridge.sendJson
import com.roasd.mobile.features.bridge.toJsonObjectList
import com.roasd.mobile.features.ui.FeatureCard
import com.roasd.mobile.features.ui.ModuleHeaderBanner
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

private val DefaultMacroButtons = listOf(
    MacroDeckButton("terminal", "Terminal", ">_", "#2563EB", "ptyxis || gnome-terminal || konsole", 0, 0),
    MacroDeckButton("screenshot", "Ekran Görüntüsü", "SCR", "#0891B2", "gnome-screenshot -i", 0, 1),
    MacroDeckButton("mute_mic", "Mikrofon Sustur", "MIC", "#DC2626", "wpctl set-mute @DEFAULT_AUDIO_SOURCE@ toggle", 0, 2),
    MacroDeckButton("media_toggle", "Oynat / Duraklat", "▶‖", "#7C3AED", "playerctl play-pause", 1, 0),
    MacroDeckButton("lock_pc", "Oturumu Kilitle", "LCK", "#D97706", "loginctl lock-session", 1, 1),
    MacroDeckButton("files", "Dosya Yöneticisi", "DIR", "#059669", "xdg-open ~", 1, 2),
)

@Composable
fun MacroDeckMonitorScreen(
    bridge: FeatureBridge,
    modifier: Modifier = Modifier,
) {
    val incoming by bridge.incomingEvents.collectAsState()
    val haptics = LocalHapticFeedback.current

    var stats by remember { mutableStateOf(FedoraSystemStats()) }
    var buttons by remember { mutableStateOf(DefaultMacroButtons) }
    var lastTriggered by remember { mutableStateOf<String?>(null) }
    var newLabel by remember { mutableStateOf("") }
    var newCommand by remember { mutableStateOf("") }

    LaunchedEffect(incoming) {
        val env = incoming ?: return@LaunchedEffect
        if (env.moduleId != FeatureModuleIds.M11_MACRO_DECK_MONITOR) return@LaunchedEffect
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
                        icon = obj.optString("icon", "BTN"),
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

    fun triggerMacro(btn: MacroDeckButton) {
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
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        ModuleHeaderBanner(
            moduleCode = "M11 · MACRO DECK & MONITOR",
            title = "Makro Deck & Fedora Sistem Monitörü",
            description = "Dokunsal titreşimli özelleştirilebilir Fedora makro tuşları ve canlı CPU/RAM/Disk/Sıcaklık telemetrisi.",
            statusLabel = if (stats.liveReceived) "Canlı Telemetri" else "Hazır",
            isActive = stats.liveReceived,
        )

        // Live Fedora telemetry cards
        FeatureCard(
            title = "Canlı Fedora Sistem Monitörü",
            subtitle = if (stats.liveReceived) {
                "Çalışma süresi: ${formatUptime(stats.uptimeSecs)}"
            } else {
                "Fedora roasd-daemon'dan 2 saniyelik sistem telemetrisi bekleniyor"
            },
        ) {
            val ramRatio = (stats.ramUsedMb.toFloat() / stats.ramTotalMb.toFloat()).coerceIn(0f, 1f)
            val diskRatio = (stats.diskUsedGb / stats.diskTotalGb).coerceIn(0f, 1f)

            TelemetryBar(
                label = "CPU Kullanımı",
                valueText = "${"%.1f".format(stats.cpuPercent)}%" +
                    (stats.cpuTempC?.let { "  •  ${"%.1f".format(it)}°C" } ?: ""),
                progress = (stats.cpuPercent / 100f).coerceIn(0f, 1f),
            )
            TelemetryBar(
                label = "RAM Bellek",
                valueText = "${"%.1f".format(stats.ramUsedMb / 1024f)} / ${"%.1f".format(stats.ramTotalMb / 1024f)} GB",
                progress = ramRatio,
            )
            TelemetryBar(
                label = "Disk Alanı",
                valueText = "${"%.1f".format(stats.diskUsedGb)} / ${"%.0f".format(stats.diskTotalGb)} GB",
                progress = diskRatio,
            )
        }

        // Tactile Macro Deck 3-column grid
        FeatureCard(
            title = "Dokunmatik Makro Deck",
            subtitle = lastTriggered?.let { "Son tetiklenen: $it" } ?: "Bir tuşa dokunarak Fedora komutunu çalıştırın",
        ) {
            buttons.chunked(3).forEach { rowButtons ->
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    rowButtons.forEach { btn ->
                        val tileColor = parseHexColorOrDefault(btn.colorHex, MaterialTheme.colorScheme.primary)
                        Card(
                            modifier = Modifier
                                .weight(1f)
                                .height(92.dp),
                            onClick = { triggerMacro(btn) },
                            shape = RoundedCornerShape(18.dp),
                            colors = CardDefaults.cardColors(containerColor = tileColor.copy(alpha = 0.18f)),
                        ) {
                            Column(
                                modifier = Modifier
                                    .fillMaxSize()
                                    .padding(10.dp),
                                verticalArrangement = Arrangement.SpaceBetween,
                                horizontalAlignment = Alignment.Start,
                            ) {
                                Surface(
                                    shape = RoundedCornerShape(8.dp),
                                    color = tileColor.copy(alpha = 0.28f),
                                ) {
                                    Text(
                                        text = btn.icon,
                                        modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                                        style = MaterialTheme.typography.labelSmall,
                                        fontWeight = FontWeight.Bold,
                                        color = tileColor,
                                    )
                                }
                                Text(
                                    text = btn.label,
                                    style = MaterialTheme.typography.labelMedium,
                                    fontWeight = FontWeight.SemiBold,
                                    maxLines = 2,
                                )
                            }
                        }
                    }
                    repeat(3 - rowButtons.size) {
                        Spacer(modifier = Modifier.weight(1f))
                    }
                }
            }
        }

        // Add custom macro button
        FeatureCard(
            title = "Yeni Makro Tuşu Ekle",
            subtitle = "Yeni kısayolu Fedora'daki macro_deck_layout ile senkronize eder",
        ) {
            OutlinedTextField(
                value = newLabel,
                onValueChange = { newLabel = it },
                modifier = Modifier.fillMaxWidth(),
                singleLine = true,
                label = { Text("Tuş Etiketi (örn. VS Code)") },
            )
            OutlinedTextField(
                value = newCommand,
                onValueChange = { newCommand = it },
                modifier = Modifier.fillMaxWidth(),
                singleLine = true,
                label = { Text("Fedora Komutu (örn. code ~)") },
            )
            Button(
                modifier = Modifier.fillMaxWidth(),
                enabled = newLabel.isNotBlank() && newCommand.isNotBlank(),
                onClick = {
                    val idx = buttons.size
                    val next = MacroDeckButton(
                        id = "custom_${System.currentTimeMillis()}",
                        label = newLabel.trim(),
                        icon = newLabel.trim().take(3).uppercase(),
                        colorHex = "#0EA5E9",
                        command = newCommand.trim(),
                        row = idx / 3,
                        col = idx % 3,
                    )
                    syncLayout(buttons + next)
                    newLabel = ""
                    newCommand = ""
                },
            ) {
                Text("Makro Ekle ve Senkronize Et")
            }
        }
    }
}

@Composable
private fun TelemetryBar(label: String, valueText: String, progress: Float) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(label, style = MaterialTheme.typography.labelMedium)
            Text(
                valueText,
                style = MaterialTheme.typography.labelMedium,
                fontWeight = FontWeight.SemiBold,
            )
        }
        LinearProgressIndicator(
            progress = { progress },
            modifier = Modifier
                .fillMaxWidth()
                .height(8.dp),
        )
    }
}

private fun formatUptime(secs: Long): String {
    val hours = secs / 3600
    val mins = (secs % 3600) / 60
    return "${hours}s ${mins}dk"
}

private fun parseHexColorOrDefault(hex: String, fallback: Color): Color {
    return runCatching {
        Color(android.graphics.Color.parseColor(hex))
    }.getOrDefault(fallback)
}
