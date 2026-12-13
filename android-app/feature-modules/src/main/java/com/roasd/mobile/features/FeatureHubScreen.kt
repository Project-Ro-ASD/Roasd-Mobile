package com.roasd.mobile.features

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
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
import com.roasd.mobile.features.ui.CleanBackTopBar
import com.roasd.mobile.features.ui.CleanSectionHeader
import com.roasd.mobile.features.ui.CleanToolListCard
import com.roasd.mobile.features.ui.ToolIconKind

enum class ToolSection(val title: String) {
    MEDIA_AND_SCREEN("Medya ve Ekran"),
    CONTROL("Kontrol"),
    SMART("Akıllı Özellikler"),
}

enum class FeatureModuleRoute(
    val title: String,
    val subtitle: String,
    val section: ToolSection,
    val icon: ToolIconKind,
) {
    M06_SCREEN_MIRROR(
        title = "Ekran Yansıtma",
        subtitle = "Telefon ekranını bilgisayarda izle",
        section = ToolSection.MEDIA_AND_SCREEN,
        icon = ToolIconKind.SCREEN,
    ),
    M07_WEBCAM(
        title = "Telefon Kamerası",
        subtitle = "Bilgisayarda web kamerası kullan",
        section = ToolSection.MEDIA_AND_SCREEN,
        icon = ToolIconKind.CAMERA,
    ),
    M08_AUDIO_BRIDGE(
        title = "Ses Köprüsü",
        subtitle = "Kablosuz mikrofon ve hoparlör",
        section = ToolSection.MEDIA_AND_SCREEN,
        icon = ToolIconKind.AUDIO,
    ),
    M09_PIPEWIRE_MIXER(
        title = "Uygulama Sesleri",
        subtitle = "Bilgisayar uygulama seslerini ayarla",
        section = ToolSection.MEDIA_AND_SCREEN,
        icon = ToolIconKind.MIXER,
    ),
    M10_WAYLAND_INPUT(
        title = "Touchpad ve Sunum",
        subtitle = "İmleç, klavye ve lazer işaretçi",
        section = ToolSection.CONTROL,
        icon = ToolIconKind.TOUCHPAD,
    ),
    M11_MACRO_DECK(
        title = "Kısayollar ve Sistem",
        subtitle = "Hızlı tuşlar ve sistem durumu",
        section = ToolSection.CONTROL,
        icon = ToolIconKind.SHORTCUTS,
    ),
    M12_M13_NOTIF_OTP(
        title = "Bildirimler ve Sessiz Mod",
        subtitle = "Bildirim, kod ve sessiz mod",
        section = ToolSection.SMART,
        icon = ToolIconKind.NOTIFICATIONS,
    ),
    M14_PROXIMITY_LOCK(
        title = "Yakınlık Kilidi",
        subtitle = "Uzaklaşınca kilitle, parmakla aç",
        section = ToolSection.SMART,
        icon = ToolIconKind.LOCK,
    ),
    M15_BATTERY_GUARD(
        title = "Pil Koruması",
        subtitle = "Şarj sınırı ve sıcaklık takibi",
        section = ToolSection.SMART,
        icon = ToolIconKind.BATTERY,
    ),
    M16_LOCALHOST(
        title = "Yerel Site Önizleme",
        subtitle = "Geliştirme sayfalarını telefonda aç",
        section = ToolSection.SMART,
        icon = ToolIconKind.WEB,
    ),
    M17_HANDOFF(
        title = "Okuma Listesi",
        subtitle = "Bağlantıları bilgisayarda sürdür",
        section = ToolSection.SMART,
        icon = ToolIconKind.BOOKMARK,
    ),
    M18_OCR_QR(
        title = "Belge ve QR Tarayıcı",
        subtitle = "Metin ve QR tara, gönder",
        section = ToolSection.SMART,
        icon = ToolIconKind.SCANNER,
    ),
    M19_AUTOMATION(
        title = "Otomasyon",
        subtitle = "Aramada sesi otomatik kıs",
        section = ToolSection.SMART,
        icon = ToolIconKind.AUTOMATION,
    ),
}

/**
 * Clean Araçlar hub: shows a calm 3-section menu list by default,
 * or opens a specific tool directly when [initialRoute] is provided.
 */
@Composable
fun FeatureHubScreen(
    bridge: FeatureBridge,
    initialRoute: FeatureModuleRoute? = null,
    modifier: Modifier = Modifier,
) {
    var activeRoute by remember(initialRoute) { mutableStateOf(initialRoute) }

    BackHandler(enabled = activeRoute != null) {
        activeRoute = null
    }

    val route = activeRoute
    if (route == null) {
        LazyColumn(
            modifier = modifier.fillMaxSize(),
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            item {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 4.dp, vertical = 4.dp),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    Text(
                        text = "Araçlar",
                        style = MaterialTheme.typography.headlineSmall,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    Text(
                        text = "Telefon ve bilgisayar için pratik yardımcılar",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            ToolSection.entries.forEach { section ->
                val sectionRoutes = FeatureModuleRoute.entries.filter { it.section == section }
                item(key = "header_${section.name}") {
                    CleanSectionHeader(
                        title = section.title,
                        modifier = Modifier.padding(top = 8.dp),
                    )
                }
                items(
                    items = sectionRoutes,
                    key = { it.name },
                ) { item ->
                    CleanToolListCard(
                        title = item.title,
                        subtitle = item.subtitle,
                        icon = item.icon,
                        onClick = { activeRoute = item },
                    )
                }
            }
        }
    } else {
        Column(modifier = modifier.fillMaxSize()) {
            CleanBackTopBar(
                title = route.title,
                onBack = { activeRoute = null },
            )
            when (route) {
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
}
