package com.roasd.mobile.features.m09

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.roasd.mobile.features.bridge.FeatureBridge
import com.roasd.mobile.features.bridge.FeatureModuleIds
import com.roasd.mobile.features.bridge.sendJson
import com.roasd.mobile.features.bridge.toJsonObjectList
import com.roasd.mobile.features.ui.FeatureCard
import com.roasd.mobile.features.ui.ModuleHeaderBanner
import com.roasd.mobile.features.ui.StatusPill
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.roundToInt

data class PipeWireAudioStream(
    val streamId: Int,
    val appName: String,
    val mediaName: String,
    val volume: Float, // 0.0..1.5
    val muted: Boolean,
)

private val PreviewDemoStreams = listOf(
    PipeWireAudioStream(101, "Firefox", "YouTube — Fedora Workstation", 0.85f, false),
    PipeWireAudioStream(102, "Spotify", "Lo-Fi Coding Beats", 0.60f, false),
    PipeWireAudioStream(103, "Discord", "Sesli Kanal", 1.00f, false),
)

/**
 * M09: Real-time per-app Fedora PipeWire audio mixer screen.
 *
 * Consumes `mixer_snapshot` from Fedora `roasd-media` and emits `mixer_set_stream`
 * updates (`stream_id`, `volume` in `0.0..=1.5`, `muted`).
 */
@Composable
fun PipeWireMixerScreen(
    bridge: FeatureBridge,
    modifier: Modifier = Modifier,
) {
    val incoming by bridge.incomingEvents.collectAsState()
    val isConnected by bridge.isConnected.collectAsState()
    var streams by remember { mutableStateOf(PreviewDemoStreams) }
    var liveSynced by remember { mutableStateOf(false) }

    LaunchedEffect(incoming) {
        val env = incoming ?: return@LaunchedEffect
        if (env.moduleId == FeatureModuleIds.M09_PIPEWIRE_MIXER && env.type == "mixer_snapshot") {
            val arr = env.dataAsJsonObject().optJSONArray("streams") ?: JSONArray()
            val parsed = arr.toJsonObjectList().map { obj ->
                PipeWireAudioStream(
                    streamId = obj.optInt("stream_id"),
                    appName = obj.optString("app_name", "Bilinmeyen Uygulama"),
                    mediaName = obj.optString("media_name", ""),
                    volume = obj.optDouble("volume", 1.0).toFloat().coerceIn(0f, 1.5f),
                    muted = obj.optBoolean("muted", false),
                )
            }
            streams = parsed
            liveSynced = true
        }
    }

    fun dispatchStreamUpdate(updated: PipeWireAudioStream) {
        streams = streams.map { if (it.streamId == updated.streamId) updated else it }
        bridge.sendJson(FeatureModuleIds.M09_PIPEWIRE_MIXER, "mixer_set_stream") {
            put("stream_id", updated.streamId)
            put("volume", updated.volume.toDouble())
            put("muted", updated.muted)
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
            moduleCode = "M09 · PIPEWIRE MIXER",
            title = "Uygulama Bazlı Ses Mikseri",
            description = "Fedora PipeWire sink-input akışlarını anlık olarak telefon ekranından yönetin (%150 boost destekli).",
            statusLabel = if (liveSynced) "Canlı Senkron" else if (isConnected) "Bağlı" else "Önizleme",
            isActive = liveSynced || isConnected,
        )

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            FilledTonalButton(
                modifier = Modifier.weight(1f),
                onClick = {
                    bridge.sendPayload(
                        moduleId = FeatureModuleIds.M09_PIPEWIRE_MIXER,
                        type = "mixer_snapshot",
                        jsonData = JSONObject().put("streams", JSONArray()).toString(),
                    )
                },
            ) {
                Text("Akışları Yenile")
            }
            OutlinedButton(
                onClick = {
                    streams.forEach { s -> dispatchStreamUpdate(s.copy(muted = true)) }
                },
            ) {
                Text("Tümünü Sustur")
            }
        }

        if (streams.isEmpty()) {
            FeatureCard(
                title = "Aktif Ses Akışı Yok",
                subtitle = "Fedora üzerinde bir uygulama ses çaldığında burada otomatik görünür.",
            ) {
                Text(
                    text = "PipeWire / WirePlumber üzerinden aktif sink-input bekleniyor…",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        } else {
            streams.forEach { stream ->
                val pct = (stream.volume * 100f).roundToInt()
                FeatureCard(
                    title = stream.appName,
                    subtitle = stream.mediaName.ifBlank { "Stream #${stream.streamId}" },
                    trailing = {
                        StatusPill(
                            label = if (stream.muted) "Sessiz" else "%$pct",
                            active = !stream.muted,
                            activeColor = if (pct > 100) {
                                MaterialTheme.colorScheme.tertiary
                            } else {
                                MaterialTheme.colorScheme.primary
                            },
                        )
                    },
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Slider(
                            value = stream.volume,
                            onValueChange = { v ->
                                dispatchStreamUpdate(stream.copy(volume = v.coerceIn(0f, 1.5f), muted = false))
                            },
                            valueRange = 0f..1.5f,
                            modifier = Modifier.weight(1f),
                        )
                        OutlinedButton(
                            onClick = { dispatchStreamUpdate(stream.copy(muted = !stream.muted)) },
                        ) {
                            Text(
                                text = if (stream.muted) "Aç" else "Sustur",
                                fontWeight = FontWeight.Medium,
                            )
                        }
                    }
                }
            }
        }
    }
}
