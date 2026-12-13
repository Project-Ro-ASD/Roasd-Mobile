package com.roasd.mobile.features.m07

import android.Manifest
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.roasd.mobile.features.bridge.FeatureBridge
import com.roasd.mobile.features.bridge.FeatureModuleIds
import com.roasd.mobile.features.ui.CleanActionButton
import com.roasd.mobile.features.ui.CleanCard
import com.roasd.mobile.features.ui.CleanChoiceRow
import com.roasd.mobile.features.ui.CleanStatusPill
import com.roasd.mobile.features.ui.CleanToggleRow

private data class CameraResolution(val label: String, val width: Int, val height: Int)

private val CameraResolutions = listOf(
    CameraResolution("480p", 640, 480),
    CameraResolution("720p HD", 1280, 720),
    CameraResolution("1080p FHD", 1920, 1080),
)

@Composable
fun WebcamScreen(
    bridge: FeatureBridge,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val webcamService = remember(context, bridge) { VirtualWebcamService(context, bridge) }
    val state by webcamService.state.collectAsState()
    val peerHost by bridge.peerHostAddress.collectAsState()
    var localError by remember { mutableStateOf<String?>(null) }

    val permissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission(),
    ) { granted ->
        if (granted) {
            if (peerHost.isBlank()) {
                localError = "Bilgisayar bağlantısı bulunamadı. Önce bilgisayara bağlanın."
            } else {
                localError = null
                runCatching { webcamService.startStreaming() }
                    .onFailure { localError = "Kamera başlatılamadı." }
            }
        } else {
            localError = "Kamera izni gerekli."
        }
    }

    LaunchedEffect(bridge) {
        bridge.incomingEvents.collect { env ->
            if (env.moduleId == FeatureModuleIds.M07_VIRTUAL_WEBCAM && env.type == "webcam_control") {
                runCatching { webcamService.handleIncomingControl(env.dataAsJsonObject()) }
            }
        }
    }

    DisposableEffect(webcamService) {
        onDispose { runCatching { webcamService.stopStreaming() } }
    }

    val selectedResolution = CameraResolutions.firstOrNull {
        it.width == state.config.width && it.height == state.config.height
    } ?: CameraResolutions[1]

    val displayError = localError ?: state.lastError

    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        CleanCard(
            title = "Telefon Kamerası",
            subtitle = if (state.isStreaming) {
                "Kamera bilgisayara canlı aktarılıyor"
            } else {
                "Telefonunuzu bilgisayar web kamerası olarak kullanın"
            },
            trailing = {
                CleanStatusPill(
                    label = if (state.isStreaming) "Yayında" else "Hazır",
                    active = state.isStreaming,
                )
            },
        ) {
            CleanActionButton(
                label = if (state.isStreaming) "Durdur" else "Başlat",
                isDestructive = state.isStreaming,
                modifier = Modifier.fillMaxWidth(),
                onClick = {
                    if (state.isStreaming) {
                        runCatching { webcamService.stopStreaming() }
                    } else if (peerHost.isBlank()) {
                        localError = "Bilgisayar bağlantısı bulunamadı. Önce bilgisayara bağlanın."
                    } else {
                        localError = null
                        runCatching { permissionLauncher.launch(Manifest.permission.CAMERA) }
                            .onFailure { localError = "Kamera izni istenemedi." }
                    }
                },
            )

            if (!displayError.isNullOrBlank()) {
                Text(
                    text = displayError,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }
        }

        CleanCard(
            title = "Lens ve Işık",
            subtitle = "Görüntü açısını ve el fenerini ayarlayın",
        ) {
            CleanChoiceRow(
                options = WebcamLens.entries,
                selected = state.config.lens,
                labelOf = { lens ->
                    when (lens) {
                        WebcamLens.BACK_WIDE -> "Arka Geniş"
                        WebcamLens.BACK_ULTRAWIDE -> "Ultra Geniş"
                        WebcamLens.FRONT -> "Ön Kamera"
                    }
                },
                onSelect = { lens -> runCatching { webcamService.switchLens(lens) } },
            )

            CleanToggleRow(
                title = "Dolgu Işığı",
                subtitle = "Düşük ışıkta arka flaşı açar",
                checked = state.config.torchEnabled,
                onCheckedChange = { enabled -> runCatching { webcamService.toggleTorch(enabled) } },
            )
        }

        CleanCard(
            title = "Görüntü Kalitesi",
            subtitle = "İhtiyacınıza göre çözünürlük seçin",
        ) {
            CleanChoiceRow(
                options = CameraResolutions,
                selected = selectedResolution,
                labelOf = { it.label },
                onSelect = { res ->
                    val updated = state.config.copy(width = res.width, height = res.height)
                    webcamService.updateConfig { updated }
                    if (state.isStreaming) {
                        if (peerHost.isBlank()) {
                            localError = "Bilgisayar bağlantısı bulunamadı. Önce bilgisayara bağlanın."
                        } else {
                            localError = null
                            runCatching {
                                webcamService.stopStreaming(notifyDaemon = false)
                                webcamService.startStreaming(updated)
                            }.onFailure { localError = "Çözünürlük değiştirilemedi." }
                        }
                    }
                },
            )
        }
    }
}
