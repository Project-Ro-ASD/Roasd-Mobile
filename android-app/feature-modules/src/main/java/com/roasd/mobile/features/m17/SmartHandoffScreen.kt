package com.roasd.mobile.features.m17

import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.roasd.mobile.features.bridge.FeatureBridge
import com.roasd.mobile.features.bridge.FeatureModuleIds
import com.roasd.mobile.features.bridge.optLongOrNull
import com.roasd.mobile.features.bridge.sendJson
import com.roasd.mobile.features.ui.CleanActionButton
import com.roasd.mobile.features.ui.CleanCard
import com.roasd.mobile.features.ui.CleanStatusPill
import org.json.JSONObject
import java.util.UUID

data class HandoffReadingItem(
    val itemId: String,
    val url: String,
    val title: String,
    val mediaTimestampSecs: Long? = null,
    val queueForLater: Boolean = false,
)

@Composable
fun SmartHandoffScreen(
    bridge: FeatureBridge,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val incoming by bridge.incomingEvents.collectAsState()

    var urlInput by remember { mutableStateOf("") }
    var readingQueue by remember { mutableStateOf<List<HandoffReadingItem>>(emptyList()) }

    LaunchedEffect(incoming) {
        val env = incoming ?: return@LaunchedEffect
        if (env.moduleId == FeatureModuleIds.M17_SMART_HANDOFF && env.type == "handoff_item") {
            val data = env.dataAsJsonObject()
            val item = HandoffReadingItem(
                itemId = data.optString("item_id", UUID.randomUUID().toString()),
                url = data.optString("url"),
                title = data.optString("title", "Paylaşılan bağlantı"),
                mediaTimestampSecs = data.optLongOrNull("media_timestamp_secs"),
                queueForLater = data.optBoolean("queue_for_later", true),
            )
            if (item.url.isNotBlank()) {
                readingQueue = listOf(item) + readingQueue.filterNot { it.itemId == item.itemId }
            }
        }
    }

    fun sendHandoff(queueForLater: Boolean) {
        val cleanUrl = urlInput.trim()
        if (cleanUrl.isEmpty()) return
        val item = HandoffReadingItem(
            itemId = UUID.randomUUID().toString(),
            url = cleanUrl,
            title = cleanUrl.removePrefix("https://").removePrefix("http://").take(42),
            mediaTimestampSecs = null,
            queueForLater = queueForLater,
        )

        bridge.sendJson(FeatureModuleIds.M17_SMART_HANDOFF, "handoff_item") {
            put("item_id", item.itemId)
            put("url", item.url)
            put("title", item.title)
            put("media_timestamp_secs", JSONObject.NULL)
            put("queue_for_later", item.queueForLater)
        }

        if (queueForLater) {
            readingQueue = listOf(item) + readingQueue
        }
        urlInput = ""
    }

    fun openOnPhone(item: HandoffReadingItem) {
        val finalUrl = if (item.mediaTimestampSecs != null &&
            (item.url.contains("youtube.com") || item.url.contains("youtu.be")) &&
            !item.url.contains("t=")
        ) {
            val sep = if ("?" in item.url) "&" else "?"
            "${item.url}${sep}t=${item.mediaTimestampSecs}"
        } else {
            item.url
        }
        runCatching {
            context.startActivity(
                Intent(Intent.ACTION_VIEW, Uri.parse(finalUrl)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            )
        }
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        CleanCard(
            title = "Bağlantı Gönder",
            subtitle = "Bir bağlantıyı bilgisayarda açın veya sonra okumak için kaydedin",
        ) {
            OutlinedTextField(
                value = urlInput,
                onValueChange = { urlInput = it },
                modifier = Modifier.fillMaxWidth(),
                singleLine = true,
                label = { Text("Bağlantı adresi") },
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                CleanActionButton(
                    label = "Gönder",
                    modifier = Modifier.weight(1f),
                    enabled = urlInput.isNotBlank(),
                    onClick = { sendHandoff(queueForLater = false) },
                )
                CleanActionButton(
                    label = "Listeye Ekle",
                    isSecondary = true,
                    modifier = Modifier.weight(1f),
                    enabled = urlInput.isNotBlank(),
                    onClick = { sendHandoff(queueForLater = true) },
                )
            }
        }

        CleanCard(
            title = "Okuma Listesi",
            subtitle = if (readingQueue.isEmpty()) "Liste boş" else "${readingQueue.size} kayıt",
        ) {
            if (readingQueue.isEmpty()) {
                Text(
                    text = "Kaydettiğiniz bağlantılar burada görünür.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            } else {
                readingQueue.forEachIndexed { idx, item ->
                    if (idx > 0) {
                        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
                    }
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = item.title,
                                    style = MaterialTheme.typography.titleSmall,
                                    fontWeight = FontWeight.SemiBold,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                Text(
                                    text = item.url,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            item.mediaTimestampSecs?.let { ts ->
                                CleanStatusPill(label = "${ts / 60}:${"%02d".format(ts % 60)}", active = true)
                            }
                        }
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            CleanActionButton(
                                label = "Telefonda Aç",
                                isSecondary = true,
                                modifier = Modifier.weight(1f),
                                onClick = { openOnPhone(item) },
                            )
                            CleanActionButton(
                                label = "Bilgisayarda Aç",
                                isSecondary = true,
                                modifier = Modifier.weight(1f),
                                onClick = {
                                    bridge.sendJson(FeatureModuleIds.M17_SMART_HANDOFF, "handoff_item") {
                                        put("item_id", item.itemId)
                                        put("url", item.url)
                                        put("title", item.title)
                                        put("media_timestamp_secs", item.mediaTimestampSecs ?: JSONObject.NULL)
                                        put("queue_for_later", false)
                                    }
                                },
                            )
                        }
                    }
                }
            }
        }
    }
}
