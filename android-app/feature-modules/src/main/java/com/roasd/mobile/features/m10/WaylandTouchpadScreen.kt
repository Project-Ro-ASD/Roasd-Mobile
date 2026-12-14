package com.roasd.mobile.features.m10

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.roasd.mobile.features.bridge.FeatureBridge
import com.roasd.mobile.features.bridge.FeatureModuleIds
import com.roasd.mobile.features.bridge.sendJson
import com.roasd.mobile.features.ui.CleanActionButton
import com.roasd.mobile.features.ui.CleanCard
import com.roasd.mobile.features.ui.CleanSliderRow
import com.roasd.mobile.features.ui.CleanStatusPill
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONObject
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.pow

data class PointerEventPacket(
    val dx: Float = 0f,
    val dy: Float = 0f,
    val scrollX: Float = 0f,
    val scrollY: Float = 0f,
    val fingers: Int = 1,
    val gesture: String? = null,
)

data class GyroOrientation(
    val yawDeg: Float = 0f,
    val pitchDeg: Float = 0f,
    val rollDeg: Float = 0f,
    val laserActive: Boolean = false,
)

/**
 * Pure Kotlin multi-touch & gyroscope math used by touchpad input (and unit tests).
 */
object TouchpadGestureMath {
    const val WORKSPACE_SWIPE_THRESHOLD_PX: Float = 120f
    const val TAP_MAX_MOVEMENT_PX: Float = 18f
    const val TAP_MAX_DURATION_MS: Long = 220L
    const val POINTER_DEADZONE_PX: Float = 14f
    const val POINTER_FLUSH_INTERVAL_MS: Long = 25L
    const val SCROLL_FACTOR: Float = 0.35f
    const val SCROLL_FLUSH_INTERVAL_MS: Long = 35L
    const val GYRO_THROTTLE_MS: Long = 30L
    const val PINCH_DELTA_THRESHOLD: Float = 0.08f
    const val MAX_LASER_ANGLE_DEG: Float = 60f

    fun computePointerDelta(rawDx: Float, rawDy: Float, sensitivity: Float): Pair<Float, Float> {
        val speed = hypot(rawDx.toDouble(), rawDy.toDouble()).toFloat()
        val accel = (1f + (speed / 28f).pow(0.75f)).coerceIn(1f, 3.2f)
        val scale = sensitivity.coerceIn(0.4f, 3.0f) * accel
        return (rawDx * scale) to (rawDy * scale)
    }

    fun classifyTapGesture(
        maxFingers: Int,
        totalDistancePx: Float,
        durationMs: Long,
    ): String? {
        if (totalDistancePx > TAP_MAX_MOVEMENT_PX || durationMs > TAP_MAX_DURATION_MS) return null
        return when (maxFingers) {
            1 -> "tap"
            2 -> "right_click"
            else -> null
        }
    }

    fun classifyThreeFingerSwipe(totalDx: Float, totalDy: Float): String? {
        if (abs(totalDx) < WORKSPACE_SWIPE_THRESHOLD_PX) return null
        if (abs(totalDx) <= abs(totalDy) * 1.25f) return null
        return if (totalDx > 0f) "workspace_right" else "workspace_left"
    }

    fun computePinchDelta(previousSpanPx: Float, currentSpanPx: Float): Float {
        if (previousSpanPx <= 1f || currentSpanPx <= 1f) return 0f
        return (currentSpanPx - previousSpanPx) / previousSpanPx
    }

    fun integrateGyroLaser(
        current: GyroOrientation,
        gyroXRadPerSec: Float,
        gyroYRadPerSec: Float,
        gyroZRadPerSec: Float,
        dtSeconds: Float,
        smoothingAlpha: Float = 0.72f,
    ): GyroOrientation {
        val dt = dtSeconds.coerceIn(0f, 0.1f)
        val radToDeg = 57.29578f
        val rawYaw = (current.yawDeg - gyroZRadPerSec * radToDeg * dt)
            .coerceIn(-MAX_LASER_ANGLE_DEG, MAX_LASER_ANGLE_DEG)
        val rawPitch = (current.pitchDeg + gyroXRadPerSec * radToDeg * dt)
            .coerceIn(-MAX_LASER_ANGLE_DEG, MAX_LASER_ANGLE_DEG)
        val rawRoll = (current.rollDeg + gyroYRadPerSec * radToDeg * dt)
            .coerceIn(-90f, 90f)

        val alpha = smoothingAlpha.coerceIn(0.1f, 1f)
        return current.copy(
            yawDeg = current.yawDeg + (rawYaw - current.yawDeg) * alpha,
            pitchDeg = current.pitchDeg + (rawPitch - current.pitchDeg) * alpha,
            rollDeg = current.rollDeg + (rawRoll - current.rollDeg) * alpha,
        )
    }
}

class GyroLaserController(
    context: Context,
    private val bridge: FeatureBridge,
) : SensorEventListener {
    private val sensorManager = context.getSystemService(Context.SENSOR_SERVICE) as? SensorManager
    private val gyroSensor: Sensor? = sensorManager?.getDefaultSensor(Sensor.TYPE_GYROSCOPE)

    private val _orientation = MutableStateFlow(GyroOrientation())
    val orientation: StateFlow<GyroOrientation> = _orientation.asStateFlow()

    val hasGyroscope: Boolean = gyroSensor != null
    private var lastTimestampNs: Long = 0L
    private var lastEmitMs: Long = 0L

    fun startLaser() {
        val sensor = gyroSensor ?: return
        lastTimestampNs = 0L
        lastEmitMs = 0L
        _orientation.value = GyroOrientation(laserActive = true)
        runCatching { sensorManager?.registerListener(this, sensor, SensorManager.SENSOR_DELAY_GAME) }
        emitOrientation(_orientation.value)
    }

    fun recenter() {
        lastEmitMs = 0L
        val next = GyroOrientation(laserActive = _orientation.value.laserActive)
        _orientation.value = next
        emitOrientation(next)
    }

    fun stopLaser() {
        runCatching { sensorManager?.unregisterListener(this) }
        val next = _orientation.value.copy(laserActive = false)
        _orientation.value = next
        emitOrientation(next)
    }

    override fun onSensorChanged(event: SensorEvent) {
        if (event.sensor.type != Sensor.TYPE_GYROSCOPE || !_orientation.value.laserActive) return
        if (lastTimestampNs == 0L) {
            lastTimestampNs = event.timestamp
            return
        }
        val dtSec = (event.timestamp - lastTimestampNs) / 1_000_000_000f
        lastTimestampNs = event.timestamp

        val updated = TouchpadGestureMath.integrateGyroLaser(
            current = _orientation.value,
            gyroXRadPerSec = event.values[0],
            gyroYRadPerSec = event.values[1],
            gyroZRadPerSec = event.values[2],
            dtSeconds = dtSec,
        )
        _orientation.value = updated
        val nowMs = System.currentTimeMillis()
        if (nowMs - lastEmitMs >= TouchpadGestureMath.GYRO_THROTTLE_MS) {
            lastEmitMs = nowMs
            emitOrientation(updated)
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit

    private fun emitOrientation(o: GyroOrientation) {
        bridge.sendJson(FeatureModuleIds.M10_WAYLAND_INPUT, "input_gyro_laser") {
            put("yaw_deg", o.yawDeg.toDouble())
            put("pitch_deg", o.pitchDeg.toDouble())
            put("roll_deg", o.rollDeg.toDouble())
            put("laser_active", o.laserActive)
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun WaylandTouchpadScreen(
    bridge: FeatureBridge,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val gyroController = remember(context, bridge) { GyroLaserController(context, bridge) }
    val gyroState by gyroController.orientation.collectAsState()

    var sensitivity by remember { mutableFloatStateOf(1.3f) }
    var lastGestureLabel by remember { mutableStateOf("Parmağınızı kaydırın") }
    var keyboardText by remember { mutableStateOf("") }

    DisposableEffect(gyroController) {
        onDispose { gyroController.stopLaser() }
    }

    fun sendPointer(packet: PointerEventPacket) {
        bridge.sendJson(FeatureModuleIds.M10_WAYLAND_INPUT, "input_pointer") {
            put("dx", packet.dx.toDouble())
            put("dy", packet.dy.toDouble())
            put("scroll_x", packet.scrollX.toDouble())
            put("scroll_y", packet.scrollY.toDouble())
            put("fingers", packet.fingers)
            put("gesture", packet.gesture ?: JSONObject.NULL)
        }
    }

    fun sendKeyboard(text: String? = null, keyCombo: String? = null) {
        bridge.sendJson(FeatureModuleIds.M10_WAYLAND_INPUT, "input_keyboard") {
            put("text", text ?: JSONObject.NULL)
            put("key_combo", keyCombo ?: JSONObject.NULL)
        }
    }

    fun triggerQuickMacro(macroId: String, feedbackLabel: String) {
        bridge.sendJson(FeatureModuleIds.M11_MACRO_DECK_MONITOR, "macro_trigger") {
            put("macro_id", macroId)
        }
        lastGestureLabel = feedbackLabel
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        CleanCard(
            title = "Dokunmatik Yüzey",
            subtitle = "1 parmak: imleç · 2 parmak: kaydır · 3 parmak: masaüstü",
        ) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(240.dp)
                    .clip(RoundedCornerShape(16.dp))
                    .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f))
                    .border(
                        BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.7f)),
                        RoundedCornerShape(16.dp),
                    )
                    .pointerInput(sensitivity) {
                        awaitEachGesture {
                            val downTime = System.currentTimeMillis()
                            var maxFingers = 0
                            var totalDistance = 0f
                            var deadzonePassed = false
                            var accDx = 0f
                            var accDy = 0f
                            var lastPointerFlushMs = downTime
                            var accScrollX = 0f
                            var accScrollY = 0f
                            var lastScrollFlushMs = downTime
                            var threeFingerDx = 0f
                            var threeFingerDy = 0f
                            var threeFingerFired = false
                            var prevPinchSpan = 0f

                            fun flushPointer(force: Boolean) {
                                if (accDx == 0f && accDy == 0f) return
                                val now = System.currentTimeMillis()
                                if (!force && now - lastPointerFlushMs < TouchpadGestureMath.POINTER_FLUSH_INTERVAL_MS) {
                                    return
                                }
                                val (dx, dy) = TouchpadGestureMath.computePointerDelta(accDx, accDy, sensitivity)
                                sendPointer(PointerEventPacket(dx = dx, dy = dy, fingers = 1))
                                accDx = 0f
                                accDy = 0f
                                lastPointerFlushMs = now
                            }

                            fun flushScroll(force: Boolean) {
                                if (accScrollX == 0f && accScrollY == 0f) return
                                val now = System.currentTimeMillis()
                                if (!force && now - lastScrollFlushMs < TouchpadGestureMath.SCROLL_FLUSH_INTERVAL_MS) {
                                    return
                                }
                                sendPointer(
                                    PointerEventPacket(
                                        scrollX = accScrollX * TouchpadGestureMath.SCROLL_FACTOR,
                                        scrollY = accScrollY * TouchpadGestureMath.SCROLL_FACTOR,
                                        fingers = 2,
                                    ),
                                )
                                accScrollX = 0f
                                accScrollY = 0f
                                lastScrollFlushMs = now
                            }

                            while (true) {
                                val event = awaitPointerEvent()
                                val pressed = event.changes.filter { it.pressed }
                                if (pressed.isEmpty()) break

                                maxFingers = maxOf(maxFingers, pressed.size)

                                when (pressed.size) {
                                    1 -> {
                                        val c = pressed[0]
                                        val delta = c.position - c.previousPosition
                                        if (delta.x != 0f || delta.y != 0f) {
                                            totalDistance += hypot(delta.x.toDouble(), delta.y.toDouble()).toFloat()
                                            if (!deadzonePassed && totalDistance >= TouchpadGestureMath.POINTER_DEADZONE_PX) {
                                                deadzonePassed = true
                                                lastPointerFlushMs = System.currentTimeMillis()
                                            }
                                            if (deadzonePassed) {
                                                accDx += delta.x
                                                accDy += delta.y
                                                flushPointer(force = false)
                                                lastGestureLabel = "İmleç hareket ediyor"
                                            }
                                            c.consume()
                                        }
                                    }
                                    2 -> {
                                        if (deadzonePassed) {
                                            flushPointer(force = true)
                                        } else {
                                            accDx = 0f
                                            accDy = 0f
                                        }
                                        val p0 = pressed[0]
                                        val p1 = pressed[1]
                                        val avgDx = ((p0.position.x - p0.previousPosition.x) +
                                            (p1.position.x - p1.previousPosition.x)) / 2f
                                        val avgDy = ((p0.position.y - p0.previousPosition.y) +
                                            (p1.position.y - p1.previousPosition.y)) / 2f
                                        val span = hypot(
                                            (p0.position.x - p1.position.x).toDouble(),
                                            (p0.position.y - p1.position.y).toDouble(),
                                        ).toFloat()

                                        val pinchDelta = TouchpadGestureMath.computePinchDelta(prevPinchSpan, span)
                                        prevPinchSpan = span

                                        if (abs(pinchDelta) >= TouchpadGestureMath.PINCH_DELTA_THRESHOLD) {
                                            flushScroll(force = true)
                                            sendPointer(
                                                PointerEventPacket(
                                                    scrollY = pinchDelta,
                                                    fingers = 2,
                                                    gesture = "pinch",
                                                ),
                                            )
                                            lastGestureLabel = if (pinchDelta > 0f) "Yakınlaştırılıyor" else "Uzaklaştırılıyor"
                                        } else if (abs(avgDx) > 0.5f || abs(avgDy) > 0.5f) {
                                            totalDistance += hypot(avgDx.toDouble(), avgDy.toDouble()).toFloat()
                                            accScrollX += avgDx
                                            accScrollY += avgDy
                                            flushScroll(force = false)
                                            lastGestureLabel = "Sayfa kaydırılıyor"
                                        }
                                        p0.consume()
                                        p1.consume()
                                    }
                                    else -> {
                                        val avgDx = pressed.map { it.position.x - it.previousPosition.x }.average().toFloat()
                                        val avgDy = pressed.map { it.position.y - it.previousPosition.y }.average().toFloat()
                                        threeFingerDx += avgDx
                                        threeFingerDy += avgDy
                                        totalDistance += hypot(avgDx.toDouble(), avgDy.toDouble()).toFloat()

                                        if (!threeFingerFired) {
                                            val swipe = TouchpadGestureMath.classifyThreeFingerSwipe(
                                                threeFingerDx,
                                                threeFingerDy,
                                            )
                                            if (swipe != null) {
                                                threeFingerFired = true
                                                sendPointer(PointerEventPacket(fingers = 3, gesture = swipe))
                                                lastGestureLabel = if (swipe == "workspace_right") {
                                                    "Sonraki masaüstü"
                                                } else {
                                                    "Önceki masaüstü"
                                                }
                                            }
                                        }
                                        pressed.forEach { it.consume() }
                                    }
                                }
                            }

                            if (deadzonePassed) {
                                flushPointer(force = true)
                            }
                            flushScroll(force = true)

                            val elapsed = System.currentTimeMillis() - downTime
                            val tap = TouchpadGestureMath.classifyTapGesture(maxFingers, totalDistance, elapsed)
                            if (tap != null) {
                                sendPointer(PointerEventPacket(fingers = maxFingers, gesture = tap))
                                lastGestureLabel = if (tap == "right_click") "Sağ tık" else "Sol tık"
                            }
                        }
                    },
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = lastGestureLabel,
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.Medium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                CleanActionButton(
                    label = "Sol Tık",
                    isSecondary = true,
                    modifier = Modifier.weight(1f),
                    onClick = {
                        sendPointer(PointerEventPacket(fingers = 1, gesture = "tap"))
                        lastGestureLabel = "Sol tık"
                    },
                )
                CleanActionButton(
                    label = "Sağ Tık",
                    isSecondary = true,
                    modifier = Modifier.weight(1f),
                    onClick = {
                        sendPointer(PointerEventPacket(fingers = 2, gesture = "right_click"))
                        lastGestureLabel = "Sağ tık"
                    },
                )
            }
        }

        CleanCard(
            title = "Hızlı Masaüstü Kumandası",
            subtitle = "Tek dokunuşla bilgisayar kısayolları ve medya kontrolü",
        ) {
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                listOf(
                    Triple("Ekran Görüntüsü", "screenshot", "Ekran görüntüsü alındı"),
                    Triple("Oynat / Duraklat", "play_pause", "Medya değiştirildi"),
                    Triple("Ses -", "vol_down", "Ses azaltıldı"),
                    Triple("Ses +", "vol_up", "Ses artırıldı"),
                    Triple("Mikrofon", "mute_mic", "Mikrofon değiştirildi"),
                    Triple("Dosyalar", "files", "Dosyalar açıldı"),
                ).forEach { (label, macroId, feedback) ->
                    CleanActionButton(
                        label = label,
                        isSecondary = true,
                        onClick = { triggerQuickMacro(macroId, feedback) },
                    )
                }
            }
        }

        CleanCard(
            title = "Sunum Lazeri",
            subtitle = if (gyroController.hasGyroscope) {
                "Telefonu hareket ettirerek ekranda işaretleyin"
            } else {
                "Bu cihazda hareket sensörü bulunamadı"
            },
            trailing = {
                CleanStatusPill(
                    label = if (gyroState.laserActive) "Açık" else "Kapalı",
                    active = gyroState.laserActive,
                )
            },
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                CleanActionButton(
                    label = if (gyroState.laserActive) "Durdur" else "Başlat",
                    isDestructive = gyroState.laserActive,
                    enabled = gyroController.hasGyroscope,
                    modifier = Modifier.weight(1f),
                    onClick = {
                        if (gyroState.laserActive) gyroController.stopLaser() else gyroController.startLaser()
                    },
                )
                if (gyroState.laserActive) {
                    CleanActionButton(
                        label = "Ortala",
                        isSecondary = true,
                        onClick = { gyroController.recenter() },
                    )
                }
            }

            CleanSliderRow(
                label = "İmleç Hızı",
                valueText = "${"%.1f".format(sensitivity)}x",
                value = sensitivity,
                onValueChange = { sensitivity = it },
                valueRange = 0.5f..2.8f,
            )
        }

        CleanCard(
            title = "Klavye ve Slayt Kontrolü",
            subtitle = "Bilgisayara metin yazın veya slayt değiştirin",
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                OutlinedTextField(
                    value = keyboardText,
                    onValueChange = { keyboardText = it },
                    modifier = Modifier.weight(1f),
                    singleLine = true,
                    label = { Text("Bilgisayara yaz…") },
                )
                CleanActionButton(
                    label = "Gönder",
                    enabled = keyboardText.isNotEmpty(),
                    onClick = {
                        sendKeyboard(text = keyboardText)
                        keyboardText = ""
                    },
                )
            }

            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                listOf(
                    "Önceki Slayt" to "Left",
                    "Sonraki Slayt" to "Right",
                    "Tam Ekran" to "F11",
                    "Kopyala" to "Ctrl+C",
                    "Yapıştır" to "Ctrl+V",
                ).forEach { (label, combo) ->
                    CleanActionButton(
                        label = label,
                        isSecondary = true,
                        onClick = { sendKeyboard(keyCombo = combo) },
                    )
                }
            }
        }
    }
}
