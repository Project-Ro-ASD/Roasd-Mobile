package com.roasd.mobile.features.m08

import android.Manifest
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.roasd.mobile.features.bridge.FeatureBridge
import com.roasd.mobile.features.bridge.FeatureModuleIds
import com.roasd.mobile.features.ui.CleanActionButton
import com.roasd.mobile.features.ui.CleanCard
import com.roasd.mobile.features.ui.CleanChoiceRow
import com.roasd.mobile.features.ui.CleanStatusPill

@Composable
fun AudioBridgeScreen(
    bridge: FeatureBridge,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val engine = remember(bridge, context) { AudioBridgeEngine(bridge, context) }
    val state by engine.state.collectAsState()
    var localError by remember { mutableStateOf<String?>(null) }

    val micPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission(),
    ) { granted ->
        if (granted || state.config.direction == AudioDirection.PC_TO_PHONE_SPEAKER) {
            localError = null
            runCatching { engine.start() }
                .onFailure { localError = "Ses köprüsü başlatılamadı." }
        } else {
            localError = "Mikrofon izni gerekli."
        }
    }

    LaunchedEffect(bridge) {
        bridge.incomingEvents.collect { env ->
            if (env.moduleId == FeatureModuleIds.M08_AUDIO_BRIDGE && env.type == "audio_bridge_control") {
                runCatching { engine.handleIncomingControl(env.dataAsJsonObject()) }
            }
        }
    }

    DisposableEffect(engine) {
        onDispose { runCatching { engine.stop() } }
    }

    val directionDescription = when (state.config.direction) {
        AudioDirection.PHONE_TO_PC_MIC -> "Telefonu bilgisayar mikrofonu olarak kullanır"
        AudioDirection.PC_TO_PHONE_SPEAKER -> "Bilgisayar sesini telefon hoparlöründen çalar"
        AudioDirection.DUPLEX -> "Hem mikrofon hem hoparlör olarak çalışır"
    }

    val displayError = localError ?: state.lastError

    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        CleanCard(
            title = "Ses Köprüsü",
            subtitle = if (state.isActive) "Ses aktarımı çalışıyor" else directionDescription,
            trailing = {
                CleanStatusPill(
                    label = if (state.isActive) "Aktif" else "Kapalı",
                    active = state.isActive,
                )
            },
        ) {
            CleanActionButton(
                label = if (state.isActive) "Durdur" else "Başlat",
                isDestructive = state.isActive,
                modifier = Modifier.fillMaxWidth(),
                onClick = {
                    if (state.isActive) {
                        runCatching { engine.stop() }
                    } else if (state.config.direction == AudioDirection.PC_TO_PHONE_SPEAKER) {
                        localError = null
                        runCatching { engine.start() }
                            .onFailure { localError = "Ses köprüsü başlatılamadı." }
                    } else {
                        runCatching { micPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO) }
                            .onFailure { localError = "Mikrofon izni istenemedi." }
                    }
                },
            )

            if (state.isActive) {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (state.config.direction != AudioDirection.PC_TO_PHONE_SPEAKER) {
                        Text(
                            text = "Mikrofon Seviyesi",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        LinearProgressIndicator(
                            progress = { state.inputLevel.coerceIn(0f, 1f) },
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(6.dp)
                                .clip(RoundedCornerShape(4.dp)),
                        )
                    }
                    if (state.config.direction != AudioDirection.PHONE_TO_PC_MIC) {
                        Text(
                            text = "Hoparlör Seviyesi",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        LinearProgressIndicator(
                            progress = { state.outputLevel.coerceIn(0f, 1f) },
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(6.dp)
                                .clip(RoundedCornerShape(4.dp)),
                        )
                    }
                }
            }

            if (!displayError.isNullOrBlank()) {
                Text(
                    text = displayError,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }
        }

        CleanCard(
            title = "Kullanım Modu",
            subtitle = "Sesin aktarım yönünü ve kanalını seçin",
        ) {
            CleanChoiceRow(
                options = AudioDirection.entries,
                selected = state.config.direction,
                labelOf = { dir ->
                    when (dir) {
                        AudioDirection.PHONE_TO_PC_MIC -> "Mikrofon"
                        AudioDirection.PC_TO_PHONE_SPEAKER -> "Hoparlör"
                        AudioDirection.DUPLEX -> "Çift Yönlü"
                    }
                },
                onSelect = { dir -> engine.setDirection(dir) },
            )

            CleanChoiceRow(
                options = listOf(1, 2),
                selected = state.config.channels,
                labelOf = { if (it == 1) "Mono" else "Stereo" },
                onSelect = { ch -> engine.setChannels(ch) },
            )
        }
    }
}
