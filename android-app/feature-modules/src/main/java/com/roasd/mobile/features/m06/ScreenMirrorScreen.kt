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

private data class QuickLaunchApp(val label: String, val packageName: String)

private val DefaultQuickApps = listOf(
    QuickLaunchApp("Chrome", "com.android.chrome"),
    QuickLaunchApp("WhatsApp", "com.whatsapp"),
    QuickLaunchApp("YouTube", "com.google.android.youtube"),
    QuickLaunchApp("Notlar", "com.samsung.android.app.notes"),
    QuickLaunchApp("Galeri", "com.sec.android.gallery3d"),
)

private data class ResolutionOption(val label: String, val width: Int, val height: Int)

private val ResolutionOptions = listOf(
    ResolutionOption("720p", 720, 1280),
    ResolutionOption("1080p", 1080, 1920),
    ResolutionOption("Yatay 16:9", 1920, 1080),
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
    val desktopStartRequested by controller.desktopStartRequested.collectAsState()
    var pendingPackage by remember { mutableStateOf<String?>(null) }
    var localError by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(bridge) {
        bridge.incomingEvents.collect { env ->
            if (env.moduleId == FeatureModuleIds.M06_SCREEN_MIRROR && env.type == "screen_mirror_control") {
                runCatching { controller.handleIncomingControl(env.dataAsJsonObject()) }
            }
        }
    }

    DisposableEffect(controller) {
        onDispose { runCatching { controller.stopMirroring() } }
    }

    val projectionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartActivityForResult(),
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK && result.data != null) {
            try {
                localError = null
                val cfg = state.config.copy(packageName = pendingPackage)
                controller.startMirroring(result.resultCode, result.data!!, cfg)
            } catch (t: Throwable) {
                localError = "Ekran yansıtma başlatılamadı. Lütfen tekrar deneyin."
            }
        } else {
            pendingPackage = null
        }
    }

    fun launchCapture(packageName: String?) {
        try {
            localError = null
            pendingPackage = packageName
            val intent = controller.createCaptureIntent()
            projectionLauncher.launch(intent)
        } catch (t: Throwable) {
            localError = "Ekran paylaşım izni açılamadı."
        }
    }

    val selectedResolution = ResolutionOptions.firstOrNull {
        it.width == state.config.width && it.height == state.config.height
    } ?: ResolutionOptions[1]

    val displayError = localError ?: state.lastError

    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        if (desktopStartRequested && !state.isStreaming) {
            CleanCard(
                title = "Bilgisayar Yansıtma İsteği",
                subtitle = "Bilgisayar ekran yansıtmayı başlatmak istiyor",
                trailing = {
                    CleanStatusPill(label = "İstek", active = true)
                },
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    CleanActionButton(
                        label = "Yansıtmayı Başlat",
                        modifier = Modifier.weight(1f),
                        onClick = {
                            controller.dismissDesktopStartRequest()
                            launchCapture(packageName = state.config.packageName)
                        },
                    )
                    CleanActionButton(
                        label = "Yoksay",
                        isSecondary = true,
                        onClick = { controller.dismissDesktopStartRequest() },
                    )
                }
            }
        }

        CleanCard(
            title = "Ekran Yansıtma",
            subtitle = if (state.isStreaming) {
                "Telefon ekranı bilgisayara aktarılıyor"
            } else {
                "Telefon ekranını bilgisayarda canlı görüntüleyin"
            },
            trailing = {
                CleanStatusPill(
                    label = if (state.isStreaming) "Canlı" else "Hazır",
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
                        runCatching { controller.stopMirroring() }
                    } else {
                        launchCapture(packageName = null)
                    }
                },
            )

            if (state.isStreaming) {
                val mbSent = state.bytesSent / (1024f * 1024f)
                Text(
                    text = "Aktarılan veri: ${"%.1f".format(mbSent)} MB",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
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
            title = "Görüntü Ayarları",
            subtitle = "Çözünürlük ve akıcılık seçimi",
        ) {
            CleanChoiceRow(
                options = ResolutionOptions,
                selected = selectedResolution,
                labelOf = { it.label },
                onSelect = { opt ->
                    controller.updateConfig { it.copy(width = opt.width, height = opt.height) }
                },
            )

            CleanChoiceRow(
                options = listOf(30, 60),
                selected = state.config.fps,
                labelOf = { "$it FPS" },
                onSelect = { fps ->
                    controller.updateConfig { it.copy(fps = fps) }
                },
            )
        }

        CleanCard(
            title = "Uygulamayı Bilgisayarda Aç",
            subtitle = "Seçilen uygulamayı doğrudan yansıtır",
        ) {
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                DefaultQuickApps.forEach { app ->
                    CleanActionButton(
                        label = app.label,
                        isSecondary = state.activePackage != app.packageName,
                        onClick = {
                            if (state.isStreaming) {
                                runCatching { controller.launchSingleApp(app.packageName) }
                            } else {
                                launchCapture(packageName = app.packageName)
                            }
                        },
                    )
                }
            }
        }
    }
}
