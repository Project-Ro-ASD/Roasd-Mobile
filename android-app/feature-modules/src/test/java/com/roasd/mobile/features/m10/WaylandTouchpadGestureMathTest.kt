package com.roasd.mobile.features.m10

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WaylandTouchpadGestureMathTest {

    @Test
    fun pointerAccelerationScalesFasterSwipeMoreThanSlowMove() {
        val (slowDx, _) = TouchpadGestureMath.computePointerDelta(2f, 0f, sensitivity = 1.0f)
        val (fastDx, _) = TouchpadGestureMath.computePointerDelta(40f, 0f, sensitivity = 1.0f)

        val slowRatio = slowDx / 2f
        val fastRatio = fastDx / 40f
        assertTrue("Expected fast swipe acceleration ($fastRatio) > slow ($slowRatio)", fastRatio > slowRatio)
    }

    @Test
    fun classifiesSingleAndTwoFingerTapsAccurately() {
        assertEquals("tap", TouchpadGestureMath.classifyTapGesture(maxFingers = 1, totalDistancePx = 5f, durationMs = 110L))
        assertEquals("right_click", TouchpadGestureMath.classifyTapGesture(maxFingers = 2, totalDistancePx = 8f, durationMs = 140L))
        assertNull(TouchpadGestureMath.classifyTapGesture(maxFingers = 1, totalDistancePx = 45f, durationMs = 120L))
        assertNull(TouchpadGestureMath.classifyTapGesture(maxFingers = 2, totalDistancePx = 4f, durationMs = 500L))
    }

    @Test
    fun classifiesThreeFingerWorkspaceSwipes() {
        assertEquals("workspace_right", TouchpadGestureMath.classifyThreeFingerSwipe(totalDx = 160f, totalDy = 15f))
        assertEquals("workspace_left", TouchpadGestureMath.classifyThreeFingerSwipe(totalDx = -150f, totalDy = -20f))
        // Mostly vertical 3-finger motion should not trigger horizontal workspace switch
        assertNull(TouchpadGestureMath.classifyThreeFingerSwipe(totalDx = 130f, totalDy = 140f))
        // Short jitter below threshold
        assertNull(TouchpadGestureMath.classifyThreeFingerSwipe(totalDx = 60f, totalDy = 5f))
    }

    @Test
    fun computesPinchZoomDeltaSignAndMagnitude() {
        val zoomIn = TouchpadGestureMath.computePinchDelta(previousSpanPx = 200f, currentSpanPx = 250f)
        assertEquals(0.25f, zoomIn, 0.001f)

        val zoomOut = TouchpadGestureMath.computePinchDelta(previousSpanPx = 200f, currentSpanPx = 150f)
        assertEquals(-0.25f, zoomOut, 0.001f)
    }

    @Test
    fun integratesAndClampsGyroLaserOrientation() {
        var state = GyroOrientation(laserActive = true)
        repeat(40) {
            state = TouchpadGestureMath.integrateGyroLaser(
                current = state,
                gyroXRadPerSec = 2.0f,
                gyroYRadPerSec = 0.0f,
                gyroZRadPerSec = -3.0f,
                dtSeconds = 0.05f,
            )
        }
        assertTrue("Yaw must clamp at <= 60 deg, got ${state.yawDeg}", state.yawDeg <= TouchpadGestureMath.MAX_LASER_ANGLE_DEG)
        assertTrue("Pitch must clamp at <= 60 deg, got ${state.pitchDeg}", state.pitchDeg <= TouchpadGestureMath.MAX_LASER_ANGLE_DEG)
        assertTrue("Yaw should be positive after negative gyroZ integration", state.yawDeg > 40f)
    }
}
