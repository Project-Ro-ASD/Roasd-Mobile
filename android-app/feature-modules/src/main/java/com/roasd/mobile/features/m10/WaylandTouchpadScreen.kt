package com.roasd.mobile.features.m10

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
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
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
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
import com.roasd.mobile.features.ui.FeatureCard
import com.roasd.mobile.features.ui.ModuleHeaderBanner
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
    val gesture: String? = null, // tap | right_click | workspace_left | workspace_right | pinch
)

data class GyroOrientation(
    val yawDeg: Float = 0f,
    val pitchDeg: Float = 0f,
    val rollDeg: Float = 0f,
    val laserActive: Boolean = false,
)

/**
 * Pure Kotlin multi-touch & gyroscope math used by M10 Wayland Input (and unit tests).
 */
object TouchpadGestureMath {
    const val WORKSPACE_SWIPE_THRESHOLD_PX: Float = 120f
    const val TAP_MAX_MOVEMENT_PX: Float = 18f
    const val TAP_MAX_DURATION_MS: Long = 220L
    const val PINCH_DELTA_THRESHOLD: Float = 0.08f
    const val MAX_LASER_ANGLE_DEG: Float = 60f

    /**
     * Applies smooth non-linear pointer acceleration matching Wayland libinput ergonomics.
     */
    fun computePointerDelta(rawDx: Float, rawDy: Float, sensitivity: Float): Pair<Float, Float> {
        val speed = hypot(rawDx.toDouble(), rawDy.toDouble()).toFloat()
        val accel = (1f + (speed / 28f).pow(0.75f)).coerceIn(1f, 3.2f)
        val scale = sensitivity.coerceIn(0.4f, 3.0f) * accel
        return (rawDx * scale) to (rawDy * scale)
    }

    /**
     * Classifies a completed tap gesture by finger count, total travel distance, and hold time.
     */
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

    /**
     * Classifies a 3-finger horizontal workspace swipe (`workspace_left` / `workspace_right`).
     */
    fun classifyThreeFingerSwipe(totalDx: Float, totalDy: Float): String? {
        if (abs(totalDx) < WORKSPACE_SWIPE_THRESHOLD_PX) return null
        if (abs(totalDx) <= abs(totalDy) * 1.25f) return null
        return if (totalDx > 0f) "workspace_right" else "workspace_left"
    }

    /**
     * Computes pinch zoom delta from previous vs current 2-finger Euclidean span.
     */
    fun computePinchDelta(previousSpanPx: Float, currentSpanPx: Float): Float {
        if (previousSpanPx <= 1f || currentSpanPx <= 1f) return 0f
        return (currentSpanPx - previousSpanPx) / previousSpanPx
    }

    /**
     * Integrates gyroscope angular velocities (rad/s) into clamped presentation laser angles (deg).
     */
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

/**
 * Native `SensorManager` (`TYPE_GYROSCOPE`) presentation laser pointer controller.
 */
class GyroLaserController(
    context: Context,
    private val bridge: FeatureBridge,
) : SensorEventListener {
    private val sensorManager = context.getSystemService(Context.SENSOR_SERVICE) as SensorManager
    private val gyroSensor: Sensor? = sensorManager.getDefaultSensor(Sensor.TYPE_GYROSCOPE)

    private val _orientation = MutableStateFlow(GyroOrientation())
    val orientation: StateFlow<GyroOrientation> = _orientation.asStateFlow()

    val hasGyroscope: Boolean = gyroSensor != null
    private var lastTimestampNs: Long = 0L

    fun startLaser() {
        val sensor = gyroSensor ?: return
        lastTimestampNs = 0L
        _orientation.value = GyroOrientation(laserActive = true)
        sensorManager.registerListener(this, sensor, SensorManager.SENSOR_DELAY_GAME)
        emitOrientation(_orientation.value)
    }

    fun recenter() {
        val next = GyroOrientation(laserActive = _orientation.value.laserActive)
        _orientation.value = next
        emitOrientation(next)
    }

    fun stopLaser() {
        sensorManager.unregisterListener(this)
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
        emitOrientation(updated)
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
    var lastGestureLabel by remember { mutableStateOf("Dokunma bekleniyor") }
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

    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        ModuleHeaderBanner(
            moduleCode = "M10 · WAYLAND INPUT",
            title = "Multi-Touch Touchpad & Jiroskop Lazer",
            description = "1 parmak imleç, 2 parmak kaydırma/sağ tık/pinch-zoom, 3 parmak Wayland masaüstü geçişi ve jiroskop sunum işaretçisi.",
            statusLabel = if (gyroState.laserActive) "Lazer Aktif" else "Touchpad Hazır",
            isActive = true,
        )

        // Multi-touch gesture canvas
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(270.dp)
                .clip(RoundedCornerShape(24.dp))
                .background(MaterialTheme.colorScheme.surfaceContainerHigh)
                .border(
                    width = 1.5.dp,
                    color = MaterialTheme.colorScheme.outlineVariant,
                    shape = RoundedCornerShape(24.dp),
                )
                .pointerInput(sensitivity) {
                    awaitEachGesture {
                        val downTime = System.currentTimeMillis()
                        var maxFingers = 0
                        var totalDistance = 0f
                        var threeFingerDx = 0f
                        var threeFingerDy = 0f
                        var threeFingerFired = false
                        var prevPinchSpan = 0f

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
                                        val (dx, dy) = TouchpadGestureMath.computePointerDelta(
                                            delta.x,
                                            delta.y,
                                            sensitivity,
                                        )
                                        sendPointer(PointerEventPacket(dx = dx, dy = dy, fingers = 1))
                                        lastGestureLabel = "İmleç (${dx.toInt()}, ${dy.toInt()})"
                                        c.consume()
                                    }
                                }
                                2 -> {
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
                                        sendPointer(
                                            PointerEventPacket(
                                                scrollY = pinchDelta,
                                                fingers = 2,
                                                gesture = "pinch",
                                            ),
                                        )
                                        lastGestureLabel = if (pinchDelta > 0f) "Pinch Yakınlaştır" else "Pinch Uzaklaştır"
                                    } else if (abs(avgDx) > 0.5f || abs(avgDy) > 0.5f) {
                                        totalDistance += hypot(avgDx.toDouble(), avgDy.toDouble()).toFloat()
                                        sendPointer(
                                            PointerEventPacket(
                                                scrollX = avgDx * 0.6f,
                                                scrollY = avgDy * 0.6f,
                                                fingers = 2,
                                            ),
                                        )
                                        lastGestureLabel = "2 Parmak Kaydırma"
                                    }
                                    p0.consume()
                                    p1.consume()
                                }
                                else -> {
                                    // 3+ fingers: workspace horizontal swipe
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
                                                "3 Parmak → Sağ Çalışma Alanı"
                                            } else {
                                                "3 Parmak ← Sol Çalışma Alanı"
                                            }
                                        }
                                    }
                                    pressed.forEach { it.consume() }
                                }
                            }
                        }

                        val elapsed = System.currentTimeMillis() - downTime
                        val tap = TouchpadGestureMath.classifyTapGesture(maxFingers, totalDistance, elapsed)
                        if (tap != null) {
                            sendPointer(PointerEventPacket(fingers = maxFingers, gesture = tap))
                            lastGestureLabel = if (tap == "right_click") "2 Parmak Sağ Tık" else "Sol Tık"
                        }
                    }
                },
            contentAlignment = Alignment.Center,
        ) {
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Text(
                    text = "WAYLAND MULTI-TOUCH YÜZEYİ",
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.primary,
                )
                Text(
                    text = lastGestureLabel,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Text(
                    text = "1P: İmleç/Tık · 2P: Kaydır/Sağ Tık/Zoom · 3P: Masaüstü",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }

        // Physical left/right mouse buttons & sensitivity
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            FilledTonalButton(
                modifier = Modifier.weight(1f),
                onClick = { sendPointer(PointerEventPacket(fingers = 1, gesture = "tap")) },
            ) {
                Text("Sol Tık")
            }
            FilledTonalButton(
                modifier = Modifier.weight(1f),
                onClick = { sendPointer(PointerEventPacket(fingers = 2, gesture = "right_click")) },
            ) {
                Text("Sağ Tık")
            }
        }

        FeatureCard(
            title = "Jiroskop Sunum Lazer İşaretçisi",
            subtitle = if (gyroController.hasGyroscope) {
                "Yaw: ${"%.1f".format(gyroState.yawDeg)}°  •  Pitch: ${"%.1f".format(gyroState.pitchDeg)}°"
            } else {
                "Bu cihazda jiroskop sensörü algılanamadı"
            },
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Button(
                    modifier = Modifier.weight(1f),
                    enabled = gyroController.hasGyroscope,
                    onClick = {
                        if (gyroState.laserActive) gyroController.stopLaser() else gyroController.startLaser()
                    },
                    colors = if (gyroState.laserActive) {
                        ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error)
                    } else {
                        ButtonDefaults.buttonColors()
                    },
                ) {
                    Text(if (gyroState.laserActive) "Lazeri Kapat" else "Sunum Lazerini Aç")
                }
                OutlinedButton(
                    enabled = gyroState.laserActive,
                    onClick = { gyroController.recenter() },
                ) {
                    Text("Ortala")
                }
            }

            Column {
                Text(
                    text = "Touchpad Hassasiyeti: ${"%.1f".format(sensitivity)}x",
                    style = MaterialTheme.typography.labelMedium,
                )
                Slider(
                    value = sensitivity,
                    onValueChange = { sensitivity = it },
                    valueRange = 0.5f..2.8f,
                )
            }
        }

        FeatureCard(
            title = "Kablosuz Klavye & Kısayollar",
            subtitle = "Metin veya kısayolu doğrudan Fedora aktif penceresine gönderir",
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                OutlinedTextField(
                    value = keyboardText,
                    onValueChange = { keyboardText = it },
                    modifier = Modifier.weight(1f),
                    singleLine = true,
                    label = { Text("Fedora'ya yaz…") },
                )
                Button(
                    enabled = keyboardText.isNotEmpty(),
                    onClick = {
                        sendKeyboard(text = keyboardText)
                        keyboardText = ""
                    },
                ) {
                    Text("Yaz")
                }
            }

            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                listOf(
                    "Super" to "Super",
                    "Önceki Slayt" to "Left",
                    "Sonraki Slayt" to "Right",
                    "Tam Ekran (F11)" to "F11",
                    "Kopyala" to "Ctrl+C",
                    "Yapıştır" to "Ctrl+V",
                ).forEach { (label, combo) ->
                    OutlinedButton(onClick = { sendKeyboard(keyCombo = combo) }) {
                        Text(label)
                    }
                }
            }
        }
    }
}
