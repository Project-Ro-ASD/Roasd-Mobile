package com.roasd.mobile.features.m18

import android.Manifest
import android.graphics.Bitmap
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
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
import com.roasd.mobile.features.ui.FeatureCard
import com.roasd.mobile.features.ui.ModuleHeaderBanner
import com.roasd.mobile.features.ui.StatusPill

enum class OcrScanKind(val wireValue: String, val label: String) {
    OCR_TEXT("ocr_text", "OCR Metin"),
    QR_CODE("qr_code", "QR Kod"),
    BARCODE("barcode", "Barkod"),
    PDF_SCAN("pdf_scan", "Belge / PDF"),
}

data class LocalScanHistoryEntry(
    val kind: OcrScanKind,
    val content: String,
    val injectedToWindow: Boolean,
)

/**
 * Pluggable offline capture analyzer (zero cloud dependency; ready for ML Kit / ZXing drop-in).
 */
object OfflineCaptureAnalyzer {
    fun inspectCapturedBitmap(bitmap: Bitmap, kind: OcrScanKind): String {
        val pixels = bitmap.width * bitmap.height
        var darkPixels = 0
        val step = (bitmap.width / 32).coerceAtLeast(1)
        var sampled = 0
        var y = 0
        while (y < bitmap.height) {
            var x = 0
            while (x < bitmap.width) {
                val px = bitmap.getPixel(x, y)
                val r = (px shr 16) and 0xFF
                val g = (px shr 8) and 0xFF
                val b = px and 0xFF
                val luma = (0.299 * r + 0.587 * g + 0.114 * b)
                if (luma < 110.0) darkPixels++
                sampled++
                x += step
            }
            y += step
        }
        val contrastRatio = if (sampled > 0) (darkPixels * 100) / sampled else 0
        return "[${kind.label} Yakalandı · ${bitmap.width}x${bitmap.height} (${pixels / 1000}K px, kontrast %$contrastRatio)] Metni aşağıda düzenleyip Fedora'ya gönderin."
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun OfflineOcrQrScreen(
    bridge: FeatureBridge,
    modifier: Modifier = Modifier,
) {
    var selectedKind by remember { mutableStateOf(OcrScanKind.OCR_TEXT) }
    var scannedContent by remember { mutableStateOf("") }
    var injectIntoActiveWindow by remember { mutableStateOf(true) }
    var captureMeta by remember { mutableStateOf("Sıfır bulut maliyeti · tamamen cihaz içi işleme") }
    var history by remember { mutableStateOf<List<LocalScanHistoryEntry>>(emptyList()) }

    val cameraPreviewLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.TakePicturePreview(),
    ) { bitmap ->
        if (bitmap != null) {
            captureMeta = OfflineCaptureAnalyzer.inspectCapturedBitmap(bitmap, selectedKind)
            if (scannedContent.isBlank()) {
                scannedContent = "Taranan ${selectedKind.label} içeriği"
            }
        }
    }

    val permissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission(),
    ) { granted ->
        if (granted) {
            cameraPreviewLauncher.launch(null)
        }
    }

    fun dispatchScanResult() {
        val content = scannedContent.trim()
        if (content.isEmpty()) return

        bridge.sendJson(FeatureModuleIds.M18_OFFLINE_OCR_QR, "ocr_qr_result") {
            put("kind", selectedKind.wireValue)
            put("content", content)
            put("inject_into_active_window", injectIntoActiveWindow)
        }

        history = (listOf(LocalScanHistoryEntry(selectedKind, content, injectIntoActiveWindow)) + history).take(15)
        scannedContent = ""
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        ModuleHeaderBanner(
            moduleCode = "M18 · OFFLINE OCR & QR INJECTOR",
            title = "Çevrimdışı OCR & QR Tarayıcı",
            description = "Belge metni, QR veya barkodu tamamen çevrimdışı yakalayıp doğrudan Fedora aktif penceresine yazdırır (wtype/ydotool).",
            statusLabel = if (injectIntoActiveWindow) "Aktif Pencereye Yaz" else "Pano Modu",
            isActive = true,
        )

        FeatureCard(
            title = "Tarama Modu & Kamera Yakalama",
            subtitle = captureMeta,
        ) {
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                OcrScanKind.entries.forEach { kind ->
                    FilterChip(
                        selected = selectedKind == kind,
                        onClick = { selectedKind = kind },
                        label = { Text(kind.label) },
                    )
                }
            }

            FilledTonalButton(
                modifier = Modifier.fillMaxWidth(),
                onClick = { permissionLauncher.launch(Manifest.permission.CAMERA) },
            ) {
                Text("S24 FE Kamera ile Yakala (${selectedKind.label})")
            }
        }

        FeatureCard(
            title = "Metin Düzenleyici & Fedora Gönderimi",
            subtitle = "Gönderim öncesi yakalanan metni düzenleyebilirsiniz",
        ) {
            OutlinedTextField(
                value = scannedContent,
                onValueChange = { scannedContent = it },
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 110.dp),
                label = { Text("OCR / QR / Barkod içeriği") },
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "Fedora aktif penceresine yaz",
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.Medium,
                    )
                    Text(
                        text = "Açıkken imlecin olduğu pencereye doğrudan yazılır; kapalıysa panoya kopyalanır.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Switch(
                    checked = injectIntoActiveWindow,
                    onCheckedChange = { injectIntoActiveWindow = it },
                )
            }

            Button(
                modifier = Modifier.fillMaxWidth(),
                enabled = scannedContent.isNotBlank(),
                onClick = { dispatchScanResult() },
            ) {
                Text(if (injectIntoActiveWindow) "Fedora Aktif Pencereye Yazdır" else "Fedora Panosuna Gönder")
            }
        }

        if (history.isNotEmpty()) {
            FeatureCard(
                title = "Yerel Tarama Geçmişi (${history.size})",
                subtitle = "Son gönderilen OCR & QR sonuçları",
            ) {
                history.forEach { item ->
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = item.kind.label,
                                style = MaterialTheme.typography.labelMedium,
                                fontWeight = FontWeight.Bold,
                            )
                            Text(
                                text = item.content,
                                style = MaterialTheme.typography.bodySmall,
                                maxLines = 2,
                            )
                        }
                        StatusPill(
                            label = if (item.injectedToWindow) "Yazıldı" else "Pano",
                            active = item.injectedToWindow,
                        )
                    }
                }
            }
        }
    }
}
