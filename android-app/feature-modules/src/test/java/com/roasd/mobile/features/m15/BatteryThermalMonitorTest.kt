package com.roasd.mobile.features.m15

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BatteryThermalMonitorTest {

    @Test
    fun triggersSamsung80PercentGuardOnceWithHysteresis() {
        val evaluator = BatteryGuardEvaluator()

        // Below 80% while charging -> no alert
        val charging79 = evaluator.evaluate(
            BatteryTelemetrySnapshot(
                percent = 79,
                charging = true,
                temperatureC = 32.0f,
                chargeLimitPercent = 80,
            ),
        )
        assertEquals(BatteryGuardAlertKind.NONE, charging79.alertKind)
        assertFalse(charging79.shouldNotifyNow)

        // Hits 80% while charging -> alert fires immediately
        val hit80 = evaluator.evaluate(
            BatteryTelemetrySnapshot(
                percent = 80,
                charging = true,
                temperatureC = 33.5f,
                chargeLimitPercent = 80,
            ),
        )
        assertEquals(BatteryGuardAlertKind.CHARGE_LIMIT_REACHED, hit80.alertKind)
        assertTrue(hit80.shouldNotifyNow)

        // Remains at 81% while still plugged -> stays in guard state without spamming
        val still81 = evaluator.evaluate(
            BatteryTelemetrySnapshot(
                percent = 81,
                charging = true,
                temperatureC = 33.5f,
                chargeLimitPercent = 80,
            ),
        )
        assertEquals(BatteryGuardAlertKind.CHARGE_LIMIT_REACHED, still81.alertKind)
        assertFalse(still81.shouldNotifyNow)

        // Unplugged -> resets hysteresis so next charging session notifies again
        val unplugged = evaluator.evaluate(
            BatteryTelemetrySnapshot(
                percent = 80,
                charging = false,
                temperatureC = 31.0f,
                chargeLimitPercent = 80,
            ),
        )
        assertEquals(BatteryGuardAlertKind.NONE, unplugged.alertKind)

        val repluggedAt80 = evaluator.evaluate(
            BatteryTelemetrySnapshot(
                percent = 80,
                charging = true,
                temperatureC = 31.5f,
                chargeLimitPercent = 80,
            ),
        )
        assertEquals(BatteryGuardAlertKind.CHARGE_LIMIT_REACHED, repluggedAt80.alertKind)
        assertTrue(repluggedAt80.shouldNotifyNow)
    }

    @Test
    fun prioritizesOverheatOverChargeGuard() {
        val evaluator = BatteryGuardEvaluator(overheatThresholdC = 42.0f)
        val hot = evaluator.evaluate(
            BatteryTelemetrySnapshot(
                percent = 85,
                charging = true,
                temperatureC = 43.2f,
                chargeLimitPercent = 80,
            ),
        )
        assertEquals(BatteryGuardAlertKind.OVERHEAT, hot.alertKind)
        assertTrue(hot.shouldNotifyNow)
    }

    @Test
    fun triggersLowBatteryOnlyWhenNotCharging() {
        val evaluator = BatteryGuardEvaluator(lowBatteryThresholdPercent = 15)
        val lowDischarging = evaluator.evaluate(
            BatteryTelemetrySnapshot(percent = 12, charging = false, temperatureC = 28.0f),
        )
        assertEquals(BatteryGuardAlertKind.LOW_BATTERY, lowDischarging.alertKind)

        val lowCharging = evaluator.evaluate(
            BatteryTelemetrySnapshot(percent = 12, charging = true, temperatureC = 28.0f),
        )
        assertEquals(BatteryGuardAlertKind.NONE, lowCharging.alertKind)
    }

    @Test
    fun normalizesMicroAmpsToMilliAmps() {
        assertEquals(1850, BatteryGuardEvaluator.normalizeCurrentToMa(1_850_000))
        assertEquals(-420, BatteryGuardEvaluator.normalizeCurrentToMa(-420_000))
        assertEquals(950, BatteryGuardEvaluator.normalizeCurrentToMa(950))
    }
}
