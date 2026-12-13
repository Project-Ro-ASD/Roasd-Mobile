package com.roasd.mobile.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.roasd.mobile.core.IncomingFeatureEvent
import com.roasd.mobile.core.ModuleId
import com.roasd.mobile.core.RoasdPorts

/**
 * Clean, zero-circular-dependency hook points for `:feature-modules` (M06..M19).
 * The coordinator plugs the concrete Compose screens from `:feature-modules` here
 * once both `:app` and `:feature-modules` are wired together in Gradle.
 */
data class FeatureTabHooks(
    val mediaAndInputContent: (@Composable (sendPayload: (String, String, String) -> Unit, lastEvent: IncomingFeatureEvent?) -> Unit)? = null,
    val smartAndAutoContent: (@Composable (sendPayload: (String, String, String) -> Unit, lastEvent: IncomingFeatureEvent?) -> Unit)? = null
)

private data class FeatureHookSpec(
    val moduleId: ModuleId,
    val subtitle: String,
    val endpointLabel: String
)

private val mediaInputSpecs = listOf(
    FeatureHookSpec(ModuleId.M06ScreenMirror, "MediaProjection + VirtualDisplay H.264/H.265 DeX benzeri yansıtma", "TCP :${RoasdPorts.SCREEN_STREAM_TCP}"),
    FeatureHookSpec(ModuleId.M07VirtualWebcam, "S24 FE Camera2 (Wide / Ultrawide / Front + Flaş) -> v4l2loopback", "UDP :${RoasdPorts.WEBCAM_STREAM_UDP}"),
    FeatureHookSpec(ModuleId.M08AudioBridge, "Çift yönlü düşük gecikmeli Opus mikrofon / hoparlör akışı", "UDP :${RoasdPorts.AUDIO_BRIDGE_UDP}"),
    FeatureHookSpec(ModuleId.M09PipeWireMixer, "Fedora uygulama bazlı PipeWire ses mikseri & sessize alma", "Kontrol :${RoasdPorts.CONTROL_TLS_TCP}"),
    FeatureHookSpec(ModuleId.M10WaylandInput, "Wayland çoklu dokunmatik Touchpad + Jiroskop sunum lazeri", "Kontrol :${RoasdPorts.CONTROL_TLS_TCP}"),
    FeatureHookSpec(ModuleId.M11MacroDeckMonitor, "Dokunmatik Makro Deck + canlı Fedora CPU/RAM/Sıcaklık monitörü", "Kontrol :${RoasdPorts.CONTROL_TLS_TCP}")
)

private val smartAutoSpecs = listOf(
    FeatureHookSpec(ModuleId.M12SmartNotifications, "Çift yönlü Rahatsız Etme (DND) & görselli bildirim yanıtı", "NotificationListener"),
    FeatureHookSpec(ModuleId.M13OtpCapture, "Operatörsüz yerel 2FA/OTP yakalayıcı (TR/EN, 60sn pano imha)", "Yerel RegEx"),
    FeatureHookSpec(ModuleId.M14BleProximityLock, "BLE RSSI yakınlık kilidi & S24 FE parmak izi biyometrik onay", "BLE + BiometricPrompt"),
    FeatureHookSpec(ModuleId.M15BatteryThermal, "Canlı pil/mA/mV/sıcaklık telemetrisi & %80 Samsung Pil Koruma", "BatteryManager"),
    FeatureHookSpec(ModuleId.M16LocalhostTunnel, "Tek tıkla Fedora localhost port tünelleme & QR önizleme", "TCP Tünel"),
    FeatureHookSpec(ModuleId.M17SmartHandoff, "Zaman damgalı URL/Video devam ettirme & çevrimdışı okuma kuyruğu", "Handoff"),
    FeatureHookSpec(ModuleId.M18OfflineOcrQr, "Çevrimdışı OCR/QR tarayıcı -> Fedora aktif pencereye doğrudan yazma", "On-Device OCR"),
    FeatureHookSpec(ModuleId.M19AutomationEngine, "Telefon çağrısında Fedora PipeWire otomatik ses kısma (ducking)", "TelephonyCallback")
)

@Composable
fun MediaInputTabScreen(
    hooks: FeatureTabHooks,
    lastEvent: IncomingFeatureEvent?,
    onDispatchPayload: (moduleIdWire: String, type: String, jsonData: String) -> Unit
) {
    val external = hooks.mediaAndInputContent
    if (external != null) {
        external(onDispatchPayload, lastEvent)
    } else {
        FeatureHookCatalog(
            headerTitle = "Medya, Kamera ve Wayland Giriş (M06–M11)",
            headerSubtitle = "S24 FE donanım modülleri için :feature-modules bağlantı kancası hazır.",
            specs = mediaInputSpecs,
            lastEvent = lastEvent
        )
    }
}

@Composable
fun SmartAutomationTabScreen(
    hooks: FeatureTabHooks,
    lastEvent: IncomingFeatureEvent?,
    onDispatchPayload: (moduleIdWire: String, type: String, jsonData: String) -> Unit
) {
    val external = hooks.smartAndAutoContent
    if (external != null) {
        external(onDispatchPayload, lastEvent)
    } else {
        FeatureHookCatalog(
            headerTitle = "Akıllı Yaşam, Güvenlik ve Otomasyon (M12–M19)",
            headerSubtitle = "Bildirim, OTP, BLE kilit, pil koruması ve otomasyon kancaları hazır.",
            specs = smartAutoSpecs,
            lastEvent = lastEvent
        )
    }
}

@Composable
private fun FeatureHookCatalog(
    headerTitle: String,
    headerSubtitle: String,
    specs: List<FeatureHookSpec>,
    lastEvent: IncomingFeatureEvent?
) {
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        item {
            Column(modifier = Modifier.fillMaxWidth()) {
                Text(headerTitle, style = MaterialTheme.typography.headlineSmall)
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    headerSubtitle,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }

        if (lastEvent != null) {
            item {
                Card(
                    colors = CardDefaults.cardColors(
                        containerColor = MaterialTheme.colorScheme.secondaryContainer
                    )
                ) {
                    Column(modifier = Modifier.padding(12.dp)) {
                        Text(
                            "Son Gelen Modül Olayı: ${lastEvent.moduleId} (${lastEvent.type})",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSecondaryContainer
                        )
                        Text(
                            lastEvent.jsonData.take(140),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSecondaryContainer
                        )
                    }
                }
            }
        }

        items(specs, key = { it.moduleId.wireName }) { spec ->
            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(
                    containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f)
                )
            ) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "M%02d · %s".format(spec.moduleId.number, spec.moduleId.title),
                            style = MaterialTheme.typography.titleMedium,
                            modifier = Modifier.weight(1f)
                        )
                        AssistChip(
                            onClick = {},
                            label = { Text(spec.endpointLabel) }
                        )
                    }
                    Spacer(modifier = Modifier.height(6.dp))
                    Text(
                        text = spec.subtitle,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }
    }
}
