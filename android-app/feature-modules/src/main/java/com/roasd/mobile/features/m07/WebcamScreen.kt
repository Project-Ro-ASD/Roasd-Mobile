package com.roasd.mobile.features.m07

import android.Manifest
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.roasd.mobile.features.bridge.FeatureBridge
import com.roasd.mobile.features.bridge.FeatureModuleIds
import com.roasd.mobile.features.bridge.RoasdPorts
import com.roasd.mobile.features.ui.FeatureCard
import com.roasd.mobile.features.ui.ModuleHeaderBanner

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun WebcamScreen(
    bridge: FeatureBridge,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val webcamService = remember(context, bridge) { VirtualWebcamService(context, bridge) }
    val state by webcamService.state.collectAsState()
    val incoming by bridge.incomingEvents.collectAsState()

    val permissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission(),
    ) { granted ->
        if (granted) {
            webcamService.startStreaming()
        }
    }

    LaunchedEffect(incoming) {
        val env = incoming ?: return@LaunchedEffect
        if (env.moduleId == FeatureModuleIds.M07_VIRTUAL_WEBCAM && env.type == "webcam_control") {
            webcamService.handleIncomingControl(env.dataAsJsonObject())
        }
    }

    DisposableEffect(webcamService) {
        onDispose { webcamService.stopStreaming() }
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        ModuleHeaderBanner(
            moduleCode = "M07 · VIRTUAL WEBCAM",
            title = "S24 FE Sanal Webcam",
            description = "Camera2 sensörlerini Fedora v4l2loopback (/dev/video10) aygıtına UDP ${RoasdPorts.WEBCAM_STREAM_UDP} üzerinden MJPEG olarak aktarır.",
            statusLabel = if (state.isStreaming) "Yayında" else "Beklemede",
            isActive = state.isStreaming,
        )

        FeatureCard(
            title = "Kamera Yayını",
            subtitle = state.statusMessage,
        ) {
            Button(
                modifier = Modifier.fillMaxWidth(),
                onClick = {
                    if (state.isStreaming) {
                        webcamService.stopStreaming()
                    } else {
                        permissionLauncher.launch(Manifest.permission.CAMERA)
                    }
                },
                colors = if (state.isStreaming) {
                    ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error)
                } else {
                    ButtonDefaults.buttonColors()
                },
            ) {
                Text(if (state.isStreaming) "Webcam Yayınını Durdur" else "Webcam Yayınını Başlat")
            }

            if (state.isStreaming) {
                Text(
                    text = "Gönderilen Kare: ${state.framesSent}  •  Aktif Sensör ID: ${state.activeCameraId ?: "-"}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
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

        FeatureCard(
            title = "Lens ve Flaş Kontrolü",
            subtitle = "Samsung Galaxy S24 FE çoklu lens seçici",
        ) {
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                WebcamLens.entries.forEach { lens ->
                    FilterChip(
                        selected = state.config.lens == lens,
                        onClick = { webcamService.switchLens(lens) },
                        label = { Text(lens.label) },
                    )
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column {
                    Text("Flaş / Işık (Torch)", style = MaterialTheme.typography.bodyMedium)
                    Text(
                        "Düşük ışıklı toplantılarda dolgu ışığı sağlar",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Switch(
                    checked = state.config.torchEnabled,
                    onCheckedChange = { webcamService.toggleTorch(it) },
                )
            }
        }

        FeatureCard(
            title = "Çözünürlük ve Kalite",
            subtitle = "UDP ${RoasdPorts.WEBCAM_STREAM_UDP} bant genişliği optimizasyonu",
        ) {
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf(
                    Triple("720p HD", 1280, 720),
                    Triple("1080p FHD", 1920, 1080),
                    Triple("480p Düşük Gecikme", 640, 480),
                ).forEach { (label, w, h) ->
                    FilterChip(
                        selected = state.config.width == w && state.config.height == h,
                        onClick = { webcamService.updateConfig { it.copy(width = w, height = h) } },
                        label = { Text(label) },
                    )
                }
            }

            Column {
                Text(
                    text = "MJPEG Kalitesi: %${state.config.jpegQuality}",
                    style = MaterialTheme.typography.labelLarge,
                )
                Slider(
                    value = state.config.jpegQuality.toFloat(),
                    onValueChange = { q -> webcamService.updateConfig { it.copy(jpegQuality = q.toInt()) } },
                    valueRange = 40f..95f,
                )
            }
        }
    }
}
