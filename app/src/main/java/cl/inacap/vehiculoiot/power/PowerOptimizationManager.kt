package cl.inacap.vehiculoiot.power

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.PowerManager
import kotlin.math.abs

/**
 * Métricas reales de consumo energético y estado de optimización activa en Android.
 */
data class AndroidPowerMetrics(
    val batteryPercent: Int = 100,
    val voltageMv: Int = 0,
    val currentMa: Int = 0,
    val hasHardwareCurrentSensor: Boolean = false,
    val powerMw: Int = 0,
    val temperatureC: Float = 0f,
    val isCharging: Boolean = false,
    val systemPowerSaveMode: Boolean = false,
    val manualEcoRequested: Boolean = false,
    val ecoModeActive: Boolean = false,
    val heartbeatIntervalMs: Long = PowerOptimizationPolicy.NORMAL_HEARTBEAT_MS,
    val firestoreThrottleMs: Long = PowerOptimizationPolicy.NORMAL_FIRESTORE_THROTTLE_MS,
    val maxReconnectAttempts: Int = PowerOptimizationPolicy.NORMAL_MAX_RECONNECT_ATTEMPTS,
    val optimizationSummary: String = "Perfil Normal: HB 400 ms • Firestore 1.5 s",
)

/**
 * Política determinista de optimización activa de energía (unit-testeable).
 */
object PowerOptimizationPolicy {
    const val LOW_BATTERY_THRESHOLD_PERCENT = 20
    const val NORMAL_HEARTBEAT_MS = 400L
    const val ECO_HEARTBEAT_MS = 600L
    const val NORMAL_FIRESTORE_THROTTLE_MS = 1500L
    const val ECO_FIRESTORE_THROTTLE_MS = 5000L
    const val NORMAL_MAX_RECONNECT_ATTEMPTS = 5
    const val ECO_MAX_RECONNECT_ATTEMPTS = 3

    fun shouldActivateEcoMode(
        batteryPercent: Int,
        isCharging: Boolean,
        systemPowerSaveMode: Boolean,
        manualEcoRequested: Boolean,
    ): Boolean {
        if (manualEcoRequested || systemPowerSaveMode) return true
        return !isCharging && batteryPercent in 1..LOW_BATTERY_THRESHOLD_PERCENT
    }

    fun calculatePowerMw(currentMa: Int, voltageMv: Int): Int {
        if (currentMa == 0 || voltageMv <= 0) return 0
        return ((abs(currentMa).toLong() * voltageMv.toLong()) / 1000L).toInt()
    }

    fun buildSummary(ecoActive: Boolean, autoReason: Boolean): String {
        return if (ecoActive) {
            val trigger = if (autoReason) "Auto (Batería/Sistema)" else "Manual"
            "Modo Eco ($trigger): HB ${ECO_HEARTBEAT_MS}ms • Firestore ${ECO_FIRESTORE_THROTTLE_MS / 1000}s • MCU Sleep"
        } else {
            "Modo Normal: HB ${NORMAL_HEARTBEAT_MS}ms • Firestore 1.5s • Reconexión x$NORMAL_MAX_RECONNECT_ATTEMPTS"
        }
    }
}

/**
 * Lee telemetría energética real desde [BatteryManager] y [PowerManager]
 * para monitorear consumo y aplicar optimización activa sin servicios en segundo plano.
 */
class PowerOptimizationManager(context: Context) {

    private val appContext = context.applicationContext
    private val batteryManager =
        appContext.getSystemService(Context.BATTERY_SERVICE) as? BatteryManager
    private val powerManager =
        appContext.getSystemService(Context.POWER_SERVICE) as? PowerManager

    fun sampleMetrics(manualEcoRequested: Boolean): AndroidPowerMetrics {
        val batteryIntent = appContext.registerReceiver(
            null,
            IntentFilter(Intent.ACTION_BATTERY_CHANGED),
        )

        val level = batteryIntent?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = batteryIntent?.getIntExtra(BatteryManager.EXTRA_SCALE, -1) ?: -1
        val capacityFromProp = batteryManager?.getIntProperty(
            BatteryManager.BATTERY_PROPERTY_CAPACITY,
        ) ?: -1
        val batteryPercent = when {
            level >= 0 && scale > 0 -> ((level * 100) / scale).coerceIn(0, 100)
            capacityFromProp in 0..100 -> capacityFromProp
            else -> 100
        }

        val voltageMv = (batteryIntent?.getIntExtra(BatteryManager.EXTRA_VOLTAGE, 0) ?: 0)
            .coerceAtLeast(0)
        val tempTenths = batteryIntent?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0) ?: 0
        val temperatureC = tempTenths / 10f

        val status = batteryIntent?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
        val isCharging = status == BatteryManager.BATTERY_STATUS_CHARGING ||
            status == BatteryManager.BATTERY_STATUS_FULL

        val rawCurrentNowUa = batteryManager?.getIntProperty(
            BatteryManager.BATTERY_PROPERTY_CURRENT_NOW,
        ) ?: Int.MIN_VALUE
        val rawCurrentAvgUa = batteryManager?.getIntProperty(
            BatteryManager.BATTERY_PROPERTY_CURRENT_AVERAGE,
        ) ?: Int.MIN_VALUE

        val validUa = when {
            rawCurrentNowUa != Int.MIN_VALUE && rawCurrentNowUa != 0 -> rawCurrentNowUa
            rawCurrentAvgUa != Int.MIN_VALUE && rawCurrentAvgUa != 0 -> rawCurrentAvgUa
            else -> null
        }

        val hasCurrentSensor = validUa != null
        // Algunos fabricantes reportan µA y otros (raros) mA; normalizamos valores > 5000 como µA
        val currentMa = if (validUa != null) {
            val absVal = abs(validUa)
            if (absVal >= 1000) absVal / 1000 else absVal
        } else {
            0
        }

        val powerMw = PowerOptimizationPolicy.calculatePowerMw(currentMa, voltageMv)
        val systemPowerSave = powerManager?.isPowerSaveMode == true
        val ecoActive = PowerOptimizationPolicy.shouldActivateEcoMode(
            batteryPercent = batteryPercent,
            isCharging = isCharging,
            systemPowerSaveMode = systemPowerSave,
            manualEcoRequested = manualEcoRequested,
        )
        val autoTriggered = !manualEcoRequested && ecoActive

        return AndroidPowerMetrics(
            batteryPercent = batteryPercent,
            voltageMv = voltageMv,
            currentMa = currentMa,
            hasHardwareCurrentSensor = hasCurrentSensor,
            powerMw = powerMw,
            temperatureC = temperatureC,
            isCharging = isCharging,
            systemPowerSaveMode = systemPowerSave,
            manualEcoRequested = manualEcoRequested,
            ecoModeActive = ecoActive,
            heartbeatIntervalMs = if (ecoActive) {
                PowerOptimizationPolicy.ECO_HEARTBEAT_MS
            } else {
                PowerOptimizationPolicy.NORMAL_HEARTBEAT_MS
            },
            firestoreThrottleMs = if (ecoActive) {
                PowerOptimizationPolicy.ECO_FIRESTORE_THROTTLE_MS
            } else {
                PowerOptimizationPolicy.NORMAL_FIRESTORE_THROTTLE_MS
            },
            maxReconnectAttempts = if (ecoActive) {
                PowerOptimizationPolicy.ECO_MAX_RECONNECT_ATTEMPTS
            } else {
                PowerOptimizationPolicy.NORMAL_MAX_RECONNECT_ATTEMPTS
            },
            optimizationSummary = PowerOptimizationPolicy.buildSummary(ecoActive, autoTriggered),
        )
    }
}
