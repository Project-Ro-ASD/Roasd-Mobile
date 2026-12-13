package com.roasd.mobile.features.m06

import android.app.Activity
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
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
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
import com.roasd.mobile.features.bridge.RoasdPorts
import com.roasd.mobile.features.ui.FeatureCard
import com.roasd.mobile.features.ui.ModuleHeaderBanner

private data class QuickLaunchApp(val label: String, val packageName: String)

private val DefaultDexApps = listOf(
    QuickLaunchApp("Chrome", "com.android.chrome"),
    QuickLaunchApp("WhatsApp", "com.whatsapp"),
    QuickLaunchApp("YouTube", "com.google.android.youtube"),
    QuickLaunchApp("Samsung Notes", "com.samsung.android.app.notes"),
    QuickLaunchApp("Galeri", "com.sec.android.gallery3d"),
    QuickLaunchApp("Termux", "com.termux"),
)

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ScreenMirrorScreen(
    bridge: FeatureBridge,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val controller = remember(context, bridge) { ScreenMirrorController(context, bridge) }
    val state by controller.state.collectAsState()
    val incoming by bridge.incomingEvents.collectAsState()
    var pendingPackage by remember { mutableStateOf<String?>(null) }
    var customPackage by remember { mutableStateOf("") }

    LaunchedEffect(incoming) {
        val env = incoming ?: return@LaunchedEffect
        if (env.moduleId == FeatureModuleIds.M06_SCREEN_MIRROR && env.type == "screen_mirror_control") {
            controller.handleIncomingControl(env.dataAsJsonObject())
        }
    }

    DisposableEffect(controller) {
        onDispose { controller.stopMirroring() }
    }

    val projectionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartActivityForResult(),
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK && result.data != null) {
            val cfg = state.config.copy(packageName = pendingPackage)
            controller.startMirroring(result.resultCode, result.data!!, cfg)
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
            moduleCode = "M06 · SCREEN MIRROR",
            title = "Ekran & Tek Uygulama Yansıtma",
            description = "Galaxy S24 FE donanım H.264/H.265 kodlayıcı ile Fedora'ya düşük gecikmeli TCP ${RoasdPorts.SCREEN_STREAM_TCP} akışı ve DeX benzeri uygulama penceresi.",
            statusLabel = if (state.isStreaming) "Canlı" else "Hazır",
            isActive = state.isStreaming,
        )

        FeatureCard(
            title = "Akış Kontrolü",
            subtitle = state.statusMessage,
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Button(
                    modifier = Modifier.weight(1f),
                    onClick = {
                        if (state.isStreaming) {
                            controller.stopMirroring()
                        } else {
                            pendingPackage = null
                            projectionLauncher.launch(controller.createCaptureIntent())
                        }
                    },
                    colors = if (state.isStreaming) {
                        ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error)
                    } else {
                        ButtonDefaults.buttonColors()
                    },
                ) {
                    Text(if (state.isStreaming) "Yansıtmayı Durdur" else "Tam Ekran Başlat")
                }
                if (state.isStreaming) {
                    OutlinedButton(onClick = { controller.requestSyncFrame() }) {
                        Text("I-Frame")
                    }
                }
            }

            if (state.isStreaming) {
                val mbSent = state.bytesSent / (1024f * 1024f)
                Text(
                    text = "Kare: ${state.encodedFrames}  •  Gönderilen: ${"%.1f".format(mbSent)} MB",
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
            title = "Kodlayıcı ve Çözünürlük",
            subtitle = "S24 FE Exynos 2400e donanım kodlayıcı ayarları",
        ) {
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                listOf(
                    Triple("720p", 720, 1280),
                    Triple("1080p", 1080, 1920),
                    Triple("DeX 16:9", 1920, 1080),
                ).forEach { (label, w, h) ->
                    val selected = state.config.width == w && state.config.height == h
                    FilterChip(
                        selected = selected,
                        onClick = {
                            controller.updateConfig { it.copy(width = w, height = h) }
                        },
                        label = { Text(label) },
                    )
                }
            }

            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                VideoCodecKind.entries.forEach { codec ->
                    FilterChip(
                        selected = state.config.codec == codec,
                        onClick = { controller.updateConfig { it.copy(codec = codec) } },
                        label = { Text(codec.label) },
                    )
                }
                listOf(30, 60).forEach { fps ->
                    FilterChip(
                        selected = state.config.fps == fps,
                        onClick = { controller.updateConfig { it.copy(fps = fps) } },
                        label = { Text("$fps FPS") },
                    )
                }
            }

            Column {
                Text(
                    text = "Bitrate: ${state.config.bitrateKbps / 1000} Mbps",
                    style = MaterialTheme.typography.labelLarge,
                )
                Slider(
                    value = state.config.bitrateKbps.toFloat(),
                    onValueChange = { kbps ->
                        controller.updateConfig { it.copy(bitrateKbps = kbps.toInt()) }
                    },
                    valueRange = 2000f..20000f,
                    steps = 8,
                )
            }
        }

        FeatureCard(
            title = "Tek Uygulama (DeX Modu)",
            subtitle = "Seçilen uygulamayı doğrudan Fedora penceresinde açar",
        ) {
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                DefaultDexApps.forEach { app ->
                    FilterChip(
                        selected = state.activePackage == app.packageName,
                        onClick = {
                            if (state.isStreaming) {
                                controller.launchSingleApp(app.packageName)
                            } else {
                                pendingPackage = app.packageName
                                projectionLauncher.launch(controller.createCaptureIntent())
                            }
                        },
                        label = { Text(app.label) },
                    )
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                OutlinedTextField(
                    value = customPackage,
                    onValueChange = { customPackage = it },
                    modifier = Modifier.weight(1f),
                    singleLine = true,
                    label = { Text("Paket adı (örn. org.mozilla.firefox)") },
                )
                OutlinedButton(
                    enabled = customPackage.isNotBlank(),
                    onClick = {
                        val pkg = customPackage.trim()
                        if (state.isStreaming) {
                            controller.launchSingleApp(pkg)
                        } else {
                            pendingPackage = pkg
                            projectionLauncher.launch(controller.createCaptureIntent())
                        }
                    },
                ) {
                    Text("Aç")
                }
            }
        }
    }
}
