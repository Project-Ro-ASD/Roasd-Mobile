package com.roasd.mobile.features.m09

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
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
import com.roasd.mobile.features.ui.CleanActionButton
import com.roasd.mobile.features.ui.CleanCard
import com.roasd.mobile.features.ui.CleanStatusPill
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.roundToInt

data class PipeWireAudioStream(
    val streamId: Int,
    val appName: String,
    val mediaName: String,
    val volume: Float,
    val muted: Boolean,
)

@Composable
fun PipeWireMixerScreen(
    bridge: FeatureBridge,
    modifier: Modifier = Modifier,
) {
    val isConnected by bridge.isConnected.collectAsState()
    var streams by remember { mutableStateOf<List<PipeWireAudioStream>>(emptyList()) }
    var draggingVolumes by remember { mutableStateOf<Map<Int, Float>>(emptyMap()) }
    var liveSynced by remember { mutableStateOf(false) }

    fun requestRefresh() {
        bridge.sendPayload(
            moduleId = FeatureModuleIds.M09_PIPEWIRE_MIXER,
            type = "mixer_snapshot",
            jsonData = JSONObject().put("streams", JSONArray()).toString(),
        )
    }

    LaunchedEffect(Unit) {
        requestRefresh()
    }

    LaunchedEffect(isConnected) {
        if (isConnected) requestRefresh()
    }

    LaunchedEffect(bridge) {
        bridge.incomingEvents.collect { env ->
            if (env.moduleId == FeatureModuleIds.M09_PIPEWIRE_MIXER && env.type == "mixer_snapshot") {
                val arr = env.dataAsJsonObject().optJSONArray("streams") ?: JSONArray()
                val parsed = arr.toJsonObjectList().map { obj ->
                    PipeWireAudioStream(
                        streamId = obj.optInt("stream_id"),
                        appName = obj.optString("app_name", "Uygulama"),
                        mediaName = obj.optString("media_name", ""),
                        volume = obj.optDouble("volume", 1.0).toFloat().coerceIn(0f, 1.5f),
                        muted = obj.optBoolean("muted", false),
                    )
                }
                streams = parsed
                liveSynced = true
            }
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
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        CleanCard(
            title = "Uygulama Sesleri",
            subtitle = "Bilgisayarda açık uygulamaların sesini ayrı ayrı ayarlayın",
            trailing = {
                CleanStatusPill(
                    label = when {
                        liveSynced -> "Bağlı"
                        isConnected -> "Hazır"
                        else -> "Beklemede"
                    },
                    active = liveSynced || isConnected,
                )
            },
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                CleanActionButton(
                    label = "Yenile",
                    modifier = Modifier.weight(1f),
                    onClick = { requestRefresh() },
                )
                if (streams.isNotEmpty()) {
                    CleanActionButton(
                        label = "Tümünü Sustur",
                        isSecondary = true,
                        onClick = {
                            streams.forEach { s -> dispatchStreamUpdate(s.copy(muted = true)) }
                        },
                    )
                }
            }
        }

        CleanCard(
            title = "Açık Uygulamalar",
            subtitle = if (streams.isEmpty()) {
                "Bilgisayarda ses çalan bir uygulama açıldığında burada görünür"
            } else {
                "${streams.size} uygulama ses çalıyor"
            },
        ) {
            if (streams.isEmpty()) {
                Text(
                    text = "Aktif ses bulunmuyor.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            } else {
                streams.forEachIndexed { idx, stream ->
                    if (idx > 0) {
                        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
                    }
                    val sliderVolume = draggingVolumes[stream.streamId] ?: stream.volume
                    val pct = (sliderVolume * 100f).roundToInt()
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = stream.appName,
                                    style = MaterialTheme.typography.titleSmall,
                                    fontWeight = FontWeight.SemiBold,
                                )
                                if (stream.mediaName.isNotBlank()) {
                                    Text(
                                        text = stream.mediaName,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 1,
                                    )
                                }
                            }
                            CleanStatusPill(
                                label = if (stream.muted) "Sessiz" else "%$pct",
                                active = !stream.muted,
                            )
                        }

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            Slider(
                                value = sliderVolume,
                                onValueChange = { v ->
                                    draggingVolumes = draggingVolumes + (stream.streamId to v.coerceIn(0f, 1.5f))
                                },
                                onValueChangeFinished = {
                                    val finalVolume = draggingVolumes[stream.streamId] ?: stream.volume
                                    draggingVolumes = draggingVolumes - stream.streamId
                                    dispatchStreamUpdate(
                                        stream.copy(volume = finalVolume.coerceIn(0f, 1.5f), muted = false),
                                    )
                                },
                                valueRange = 0f..1.5f,
                                modifier = Modifier.weight(1f),
                            )
                            CleanActionButton(
                                label = if (stream.muted) "Aç" else "Sustur",
                                isSecondary = true,
                                onClick = { dispatchStreamUpdate(stream.copy(muted = !stream.muted)) },
                            )
                        }
                    }
                }
            }
        }
    }
}
