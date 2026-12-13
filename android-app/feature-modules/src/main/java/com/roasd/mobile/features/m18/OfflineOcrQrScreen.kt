package com.roasd.mobile.features.m18

import android.Manifest
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Bitmap
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.roasd.mobile.features.bridge.FeatureBridge
import com.roasd.mobile.features.bridge.FeatureModuleIds
import com.roasd.mobile.features.bridge.sendJson
import com.roasd.mobile.features.ui.CleanActionButton
import com.roasd.mobile.features.ui.CleanCard
import com.roasd.mobile.features.ui.CleanChoiceRow
import com.roasd.mobile.features.ui.CleanStatusPill
import com.roasd.mobile.features.ui.CleanToggleRow

enum class OcrScanKind(val wireValue: String, val label: String) {
    OCR_TEXT("ocr_text", "Metin"),
    QR_CODE("qr_code", "QR Kod"),
    BARCODE("barcode", "Barkod"),
    PDF_SCAN("pdf_scan", "Belge"),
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
        return "${kind.label} yakalandı (${bitmap.width}×${bitmap.height}, kontrast %$contrastRatio). Metni aşağıya girip bilgisayara gönderebilirsiniz."
    }
}

@Composable
fun OfflineOcrQrScreen(
    bridge: FeatureBridge,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    var selectedKind by remember { mutableStateOf(OcrScanKind.OCR_TEXT) }
    var scannedContent by remember { mutableStateOf("") }
    var injectIntoActiveWindow by remember { mutableStateOf(true) }
    var captureMeta by remember { mutableStateOf("Metin veya QR içeriğini girin, panodan alın veya kamerayla çekin") }
    var statusMessage by remember { mutableStateOf<String?>(null) }
    var history by remember { mutableStateOf<List<LocalScanHistoryEntry>>(emptyList()) }

    val cameraPreviewLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.TakePicturePreview(),
    ) { bitmap ->
        if (bitmap != null) {
            captureMeta = runCatching {
                OfflineCaptureAnalyzer.inspectCapturedBitmap(bitmap, selectedKind)
            }.getOrDefault("Görüntü alındı")
            statusMessage = "Görüntü yakalandı — metni aşağıya yazabilir veya panodan alabilirsiniz."
        }
    }

    val permissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission(),
    ) { granted ->
        if (granted) {
            runCatching { cameraPreviewLauncher.launch(null) }
        }
    }

    fun importFromClipboard() {
        val clipboard = runCatching {
            context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        }.getOrNull()
        val clipText = runCatching {
            clipboard?.primaryClip
                ?.takeIf { it.itemCount > 0 }
                ?.getItemAt(0)
                ?.coerceToText(context)
                ?.toString()
                ?.trim()
        }.getOrNull()
        if (!clipText.isNullOrBlank()) {
            scannedContent = clipText
            statusMessage = "Panodan metin alındı."
        } else {
            statusMessage = "Panoda alınabilecek metin bulunamadı."
            runCatching { Toast.makeText(context, "Pano boş", Toast.LENGTH_SHORT).show() }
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

        history = (listOf(LocalScanHistoryEntry(selectedKind, content, injectIntoActiveWindow)) + history).take(10)
        scannedContent = ""
        val confirmation = if (injectIntoActiveWindow) {
            "Bilgisayara gönderildi ve yazıldı."
        } else {
            "Bilgisayara gönderildi (panoya kopyalandı)."
        }
        statusMessage = confirmation
        runCatching { Toast.makeText(context, confirmation, Toast.LENGTH_SHORT).show() }
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        CleanCard(
            title = "Belge ve QR Tarayıcı",
            subtitle = captureMeta,
        ) {
            CleanChoiceRow(
                options = OcrScanKind.entries,
                selected = selectedKind,
                labelOf = { it.label },
                onSelect = { selectedKind = it },
            )
            CleanActionButton(
                label = "Tara",
                modifier = Modifier.fillMaxWidth(),
                onClick = {
                    runCatching { permissionLauncher.launch(Manifest.permission.CAMERA) }
                },
            )
        }

        CleanCard(
            title = "Gönderilecek Metin",
            subtitle = "QR veya metin içeriğini yazın ya da panodan alın",
        ) {
            OutlinedTextField(
                value = scannedContent,
                onValueChange = {
                    scannedContent = it
                    if (statusMessage != null) statusMessage = null
                },
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 110.dp),
                label = { Text("QR veya metin içeriği") },
            )

            CleanToggleRow(
                title = "Doğrudan yaz",
                subtitle = "Açıkken bilgisayarda imlecin olduğu yere yazılır, kapalıyken panoya kopyalanır",
                checked = injectIntoActiveWindow,
                onCheckedChange = { injectIntoActiveWindow = it },
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                CleanActionButton(
                    label = "Panodan Al",
                    isSecondary = true,
                    modifier = Modifier.weight(1f),
                    onClick = { importFromClipboard() },
                )
                CleanActionButton(
                    label = "Bilgisayara Gönder",
                    modifier = Modifier.weight(1.3f),
                    enabled = scannedContent.isNotBlank(),
                    onClick = { dispatchScanResult() },
                )
            }

            statusMessage?.let { msg ->
                Text(
                    text = msg,
                    style = MaterialTheme.typography.bodySmall,
                    fontWeight = FontWeight.Medium,
                    color = MaterialTheme.colorScheme.primary,
                )
            }
        }

        if (history.isNotEmpty()) {
            CleanCard(
                title = "Son Taramalar",
            ) {
                history.take(5).forEachIndexed { idx, item ->
                    if (idx > 0) {
                        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = item.kind.label,
                                style = MaterialTheme.typography.labelMedium,
                                fontWeight = FontWeight.SemiBold,
                            )
                            Text(
                                text = item.content,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        CleanStatusPill(
                            label = if (item.injectedToWindow) "Yazıldı" else "Panoda",
                            active = item.injectedToWindow,
                        )
                    }
                }
            }
        }
    }
}
