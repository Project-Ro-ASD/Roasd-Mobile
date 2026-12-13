package com.roasd.mobile.features

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.roasd.mobile.features.bridge.FeatureBridge
import com.roasd.mobile.features.m06.ScreenMirrorScreen
import com.roasd.mobile.features.m07.WebcamScreen
import com.roasd.mobile.features.m08.AudioBridgeScreen
import com.roasd.mobile.features.m09.PipeWireMixerScreen
import com.roasd.mobile.features.m10.WaylandTouchpadScreen
import com.roasd.mobile.features.m11.MacroDeckMonitorScreen
import com.roasd.mobile.features.m12.NotificationsDndScreen
import com.roasd.mobile.features.m14.ProximityLockScreen
import com.roasd.mobile.features.m15.BatteryGuardScreen
import com.roasd.mobile.features.m16.LocalhostPreviewScreen
import com.roasd.mobile.features.m17.SmartHandoffScreen
import com.roasd.mobile.features.m18.OfflineOcrQrScreen
import com.roasd.mobile.features.m19.AutomationScreen

enum class FeatureModuleRoute(val code: String, val shortLabel: String) {
    M06_SCREEN_MIRROR("M06", "Ekran Yansıt"),
    M07_WEBCAM("M07", "Webcam"),
    M08_AUDIO_BRIDGE("M08", "Ses Köprüsü"),
    M09_PIPEWIRE_MIXER("M09", "Mikser"),
    M10_WAYLAND_INPUT("M10", "Touchpad"),
    M11_MACRO_DECK("M11", "Makro & Monitör"),
    M12_M13_NOTIF_OTP("M12/13", "Bildirim & OTP"),
    M14_PROXIMITY_LOCK("M14", "BLE & Parmak İzi"),
    M15_BATTERY_GUARD("M15", "Pil %80"),
    M16_LOCALHOST("M16", "Localhost"),
    M17_HANDOFF("M17", "Handoff"),
    M18_OCR_QR("M18", "OCR & QR"),
    M19_AUTOMATION("M19", "Otomasyon"),
}

/**
 * Drop-in Compose hub mounting all M06..M19 screens via [FeatureBridge].
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun FeatureHubScreen(
    bridge: FeatureBridge,
    initialRoute: FeatureModuleRoute = FeatureModuleRoute.M06_SCREEN_MIRROR,
    modifier: Modifier = Modifier,
) {
    var selected by remember { mutableStateOf(initialRoute) }

    Column(modifier = modifier.fillMaxSize()) {
        FlowRow(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            FeatureModuleRoute.entries.forEach { route ->
                FilterChip(
                    selected = selected == route,
                    onClick = { selected = route },
                    label = { Text("${route.code} ${route.shortLabel}") },
                )
            }
        }
        HorizontalDivider()
        when (selected) {
            FeatureModuleRoute.M06_SCREEN_MIRROR -> ScreenMirrorScreen(bridge = bridge)
            FeatureModuleRoute.M07_WEBCAM -> WebcamScreen(bridge = bridge)
            FeatureModuleRoute.M08_AUDIO_BRIDGE -> AudioBridgeScreen(bridge = bridge)
            FeatureModuleRoute.M09_PIPEWIRE_MIXER -> PipeWireMixerScreen(bridge = bridge)
            FeatureModuleRoute.M10_WAYLAND_INPUT -> WaylandTouchpadScreen(bridge = bridge)
            FeatureModuleRoute.M11_MACRO_DECK -> MacroDeckMonitorScreen(bridge = bridge)
            FeatureModuleRoute.M12_M13_NOTIF_OTP -> NotificationsDndScreen(bridge = bridge)
            FeatureModuleRoute.M14_PROXIMITY_LOCK -> ProximityLockScreen(bridge = bridge)
            FeatureModuleRoute.M15_BATTERY_GUARD -> BatteryGuardScreen(bridge = bridge)
            FeatureModuleRoute.M16_LOCALHOST -> LocalhostPreviewScreen(bridge = bridge)
            FeatureModuleRoute.M17_HANDOFF -> SmartHandoffScreen(bridge = bridge)
            FeatureModuleRoute.M18_OCR_QR -> OfflineOcrQrScreen(bridge = bridge)
            FeatureModuleRoute.M19_AUTOMATION -> AutomationScreen(bridge = bridge)
        }
    }
}
