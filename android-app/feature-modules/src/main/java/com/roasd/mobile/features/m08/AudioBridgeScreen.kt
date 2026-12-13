package com.roasd.mobile.features.m08

import android.Manifest
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.roasd.mobile.features.bridge.FeatureBridge
import com.roasd.mobile.features.bridge.FeatureModuleIds
import com.roasd.mobile.features.bridge.RoasdPorts
import com.roasd.mobile.features.ui.FeatureCard
import com.roasd.mobile.features.ui.ModuleHeaderBanner

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun AudioBridgeScreen(
    bridge: FeatureBridge,
    modifier: Modifier = Modifier,
) {
    val engine = remember(bridge) { AudioBridgeEngine(bridge) }
    val state by engine.state.collectAsState()
    val incoming by bridge.incomingEvents.collectAsState()

    val micPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission(),
    ) { granted ->
        if (granted || state.config.direction == AudioDirection.PC_TO_PHONE_SPEAKER) {
            engine.start()
        }
    }

    LaunchedEffect(incoming) {
        val env = incoming ?: return@LaunchedEffect
        if (env.moduleId == FeatureModuleIds.M08_AUDIO_BRIDGE && env.type == "audio_bridge_control") {
            engine.handleIncomingControl(env.dataAsJsonObject())
        }
    }

    DisposableEffect(engine) {
        onDispose { engine.stop() }
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        ModuleHeaderBanner(
            moduleCode = "M08 · AUDIO BRIDGE",
            title = "Çift Yönlü Ses Köprüsü",
            description = "S24 FE'yi düşük gecikmeli UDP ${RoasdPorts.AUDIO_BRIDGE_UDP} (48kHz / 20ms) ile Fedora PipeWire mikrofonu veya hoparlörüne dönüştürür.",
            statusLabel = if (state.isActive) "Aktif" else "Kapalı",
            isActive = state.isActive,
        )

        FeatureCard(
            title = "Ses Yönü Seçimi",
            subtitle = state.config.direction.description,
        ) {
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                AudioDirection.entries.forEach { dir ->
                    FilterChip(
                        selected = state.config.direction == dir,
                        onClick = { engine.setDirection(dir) },
                        label = { Text(dir.label) },
                    )
                }
            }

            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilterChip(
                    selected = state.config.channels == 1,
                    onClick = { engine.setChannels(1) },
                    label = { Text("Mono (48 kHz)") },
                )
                FilterChip(
                    selected = state.config.channels == 2,
                    onClick = { engine.setChannels(2) },
                    label = { Text("Stereo (48 kHz)") },
                )
            }
        }

        FeatureCard(
            title = "Köprü Kontrolü ve Seviye Göstergesi",
            subtitle = state.statusMessage,
        ) {
            Button(
                modifier = Modifier.fillMaxWidth(),
                onClick = {
                    if (state.isActive) {
                        engine.stop()
                    } else if (state.config.direction == AudioDirection.PC_TO_PHONE_SPEAKER) {
                        engine.start()
                    } else {
                        micPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
                    }
                },
                colors = if (state.isActive) {
                    ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error)
                } else {
                    ButtonDefaults.buttonColors()
                },
            ) {
                Text(if (state.isActive) "Ses Köprüsünü Durdur" else "Ses Köprüsünü Başlat")
            }

            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    text = "Mikrofon Girişi (TX: ${state.packetsSent} paket)",
                    style = MaterialTheme.typography.labelMedium,
                )
                LinearProgressIndicator(
                    progress = { state.inputLevel },
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(8.dp),
                )

                Text(
                    text = "Hoparlör Çıkışı (RX: ${state.packetsReceived} paket)",
                    style = MaterialTheme.typography.labelMedium,
                )
                LinearProgressIndicator(
                    progress = { state.outputLevel },
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(8.dp),
                )
            }

            state.lastError?.let { err ->
                Text(
                    text = "Hata: $err",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }
        }
    }
}
