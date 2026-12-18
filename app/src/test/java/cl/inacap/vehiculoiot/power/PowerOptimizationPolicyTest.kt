package cl.inacap.vehiculoiot.power

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PowerOptimizationPolicyTest {

    @Test
    fun ecoModeActivatesWhenManuallyRequested() {
        assertTrue(
            PowerOptimizationPolicy.shouldActivateEcoMode(
                batteryPercent = 90,
                isCharging = true,
                systemPowerSaveMode = false,
                manualEcoRequested = true,
            )
        )
    }

    @Test
    fun ecoModeActivatesWhenSystemPowerSaveIsEnabled() {
        assertTrue(
            PowerOptimizationPolicy.shouldActivateEcoMode(
                batteryPercent = 85,
                isCharging = false,
                systemPowerSaveMode = true,
                manualEcoRequested = false,
            )
        )
    }

    @Test
    fun ecoModeActivatesAutomaticallyAtLowBatteryWhenNotCharging() {
        assertTrue(
            PowerOptimizationPolicy.shouldActivateEcoMode(
                batteryPercent = 20,
                isCharging = false,
                systemPowerSaveMode = false,
                manualEcoRequested = false,
            )
        )
        assertFalse(
            PowerOptimizationPolicy.shouldActivateEcoMode(
                batteryPercent = 20,
                isCharging = true,
                systemPowerSaveMode = false,
                manualEcoRequested = false,
            )
        )
    }

    @Test
    fun ecoModeStaysOffWhenBatteryHealthyAndNormalMode() {
        assertFalse(
            PowerOptimizationPolicy.shouldActivateEcoMode(
                batteryPercent = 65,
                isCharging = false,
                systemPowerSaveMode = false,
                manualEcoRequested = false,
            )
        )
    }

    @Test
    fun calculatePowerMwComputesExpectedMilliwatts() {
        assertEquals(988, PowerOptimizationPolicy.calculatePowerMw(currentMa = 240, voltageMv = 4120))
        assertEquals(988, PowerOptimizationPolicy.calculatePowerMw(currentMa = -240, voltageMv = 4120))
        assertEquals(0, PowerOptimizationPolicy.calculatePowerMw(currentMa = 0, voltageMv = 4120))
    }
}
