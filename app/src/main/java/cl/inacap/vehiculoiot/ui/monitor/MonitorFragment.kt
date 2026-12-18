package cl.inacap.vehiculoiot.ui.monitor

import android.content.res.ColorStateList
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.core.content.ContextCompat
import androidx.fragment.app.Fragment
import androidx.fragment.app.activityViewModels
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.LinearLayoutManager
import cl.inacap.vehiculoiot.R
import cl.inacap.vehiculoiot.bluetooth.BluetoothSppRepository
import cl.inacap.vehiculoiot.bluetooth.ConnectionStatus
import cl.inacap.vehiculoiot.bluetooth.MutualAuthStatus
import cl.inacap.vehiculoiot.bluetooth.OperatingMode
import cl.inacap.vehiculoiot.bluetooth.VehicleLiveState
import cl.inacap.vehiculoiot.databinding.FragmentMonitorBinding
import cl.inacap.vehiculoiot.model.Telemetria
import cl.inacap.vehiculoiot.power.AndroidPowerMetrics
import cl.inacap.vehiculoiot.ui.VehicleSharedViewModel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlin.time.Duration.Companion.seconds

class MonitorFragment : Fragment() {

    private var _binding: FragmentMonitorBinding? = null
    private val binding get() = _binding!!

    private val viewModel: VehicleSharedViewModel by activityViewModels()
    private val historyAdapter = TelemetriaAdapter()
    private var isSyncingEcoSwitch = false

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = FragmentMonitorBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        setupViews()
        observeViewModel()
    }

    private fun setupViews() {
        binding.rvTelemetryHistory.apply {
            layoutManager = LinearLayoutManager(requireContext())
            adapter = historyAdapter
        }

        binding.sliderSimDistance.addOnChangeListener { _, value, fromUser ->
            if (fromUser) {
                viewModel.setSimulatedSensorDistanceCm(value.toInt())
            }
        }

        binding.switchEcoMode.setOnCheckedChangeListener { _, isChecked ->
            if (!isSyncingEcoSwitch) {
                viewModel.setManualEcoMode(isChecked)
            }
        }

        binding.btnTestFailSafe.setOnClickListener {
            val paused = viewModel.togglePauseHeartbeatForTest()
            binding.btnTestFailSafe.text = if (paused) {
                getString(R.string.btn_resume_heartbeat)
            } else {
                getString(R.string.btn_test_failsafe)
            }
        }

        binding.btnResetFailSafe.setOnClickListener {
            viewModel.resetFailSafeSession()
            binding.btnTestFailSafe.text = getString(R.string.btn_test_failsafe)
        }

        binding.btnRetryFirestore.setOnClickListener {
            viewModel.refreshFirestoreHistory()
        }
    }

    private fun observeViewModel() {
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    viewModel.liveState.collect { state ->
                        renderLiveState(state)
                    }
                }
                launch {
                    viewModel.powerMetrics.collect { metrics ->
                        renderPowerMetrics(metrics)
                    }
                }
                launch {
                    // Muestrea métricas reales de BatteryManager/PowerManager solo en primer plano
                    while (isActive) {
                        viewModel.refreshPowerMetrics()
                        delay(3.seconds)
                    }
                }
                launch {
                    viewModel.telemetryHistory.collect { history ->
                        historyAdapter.submitList(history)
                        updateHistoryEmptyVisibility(history.isEmpty(), viewModel.firestoreError.value)
                    }
                }
                launch {
                    viewModel.firestoreError.collect { errorMsg ->
                        val hasError = !errorMsg.isNullOrBlank()
                        binding.tvFirestoreError.visibility = if (hasError) View.VISIBLE else View.GONE
                        binding.tvFirestoreError.text = errorMsg.orEmpty()
                        binding.btnRetryFirestore.visibility = if (hasError) View.VISIBLE else View.GONE
                        updateHistoryEmptyVisibility(
                            viewModel.telemetryHistory.value.isEmpty(),
                            errorMsg
                        )
                    }
                }
            }
        }
    }

    private fun updateHistoryEmptyVisibility(isEmpty: Boolean, errorMsg: String?) {
        binding.tvHistoryEmpty.visibility =
            if (isEmpty && errorMsg.isNullOrBlank()) View.VISIBLE else View.GONE
    }

    private fun renderPowerMetrics(metrics: AndroidPowerMetrics) {
        val ctx = requireContext()
        val colorOk = ContextCompat.getColor(ctx, R.color.status_ok)
        val colorWarn = ContextCompat.getColor(ctx, R.color.status_warning)
        val colorDanger = ContextCompat.getColor(ctx, R.color.status_danger)

        val chargingNote = if (metrics.isCharging) " • Cargando" else ""
        binding.tvAndroidBattery.text = getString(
            R.string.power_android_battery_value,
            metrics.batteryPercent,
            metrics.voltageMv,
            metrics.temperatureC,
            chargingNote
        )
        binding.tvAndroidBattery.setTextColor(
            when {
                metrics.batteryPercent <= 20 && !metrics.isCharging -> colorDanger
                metrics.batteryPercent <= 40 && !metrics.isCharging -> colorWarn
                else -> colorOk
            }
        )

        binding.tvAndroidCurrent.text = if (metrics.hasHardwareCurrentSensor) {
            getString(
                R.string.power_android_current_value,
                metrics.currentMa,
                metrics.powerMw
            )
        } else {
            getString(R.string.power_android_current_unavailable)
        }

        isSyncingEcoSwitch = true
        try {
            if (binding.switchEcoMode.isChecked != metrics.manualEcoRequested) {
                binding.switchEcoMode.isChecked = metrics.manualEcoRequested
            }
        } finally {
            isSyncingEcoSwitch = false
        }

        binding.tvPowerOptimizationSummary.text = metrics.optimizationSummary
        binding.cardPowerOptimization.strokeColor = if (metrics.ecoModeActive) colorOk else colorWarn
    }

    private fun renderLiveState(state: VehicleLiveState) {
        val ctx = requireContext()
        val colorOk = ContextCompat.getColor(ctx, R.color.status_ok)
        val colorWarn = ContextCompat.getColor(ctx, R.color.status_warning)
        val colorDanger = ContextCompat.getColor(ctx, R.color.status_danger)

        // Estado Bluetooth / Wi-Fi TCP / Reconexión Automática
        binding.tvBtStatus.text = when (state.connectionStatus) {
            ConnectionStatus.CONNECTED -> "Conectado (${state.transportLabel}): ${state.connectedDeviceName}"
            ConnectionStatus.CONNECTING -> "Conectando (${state.transportLabel})…"
            ConnectionStatus.RECONNECTING ->
                "Reconectando (${state.reconnectAttempt}/${state.maxReconnectAttempts})…"
            ConnectionStatus.LISTENING -> "Escuchando (${state.transportLabel})…"
            ConnectionStatus.ERROR -> "Error de enlace"
            ConnectionStatus.DISCONNECTED -> "Desconectado"
        }
        val statusColor = when (state.connectionStatus) {
            ConnectionStatus.CONNECTED -> colorOk
            ConnectionStatus.CONNECTING,
            ConnectionStatus.RECONNECTING,
            ConnectionStatus.LISTENING -> colorWarn
            ConnectionStatus.ERROR, ConnectionStatus.DISCONNECTED -> colorDanger
        }
        binding.tvBtStatus.setTextColor(statusColor)

        // Badge de seguridad criptográfica + autenticación mutua
        binding.tvSecurityBadge.text = when (state.mutualAuthStatus) {
            MutualAuthStatus.VERIFIED -> getString(R.string.security_badge_verified)
            MutualAuthStatus.IN_PROGRESS -> getString(R.string.security_badge_in_progress)
            MutualAuthStatus.FAILED -> getString(R.string.security_badge_failed)
            MutualAuthStatus.NONE -> getString(R.string.security_badge_idle)
        }
        binding.tvSecurityBadge.setTextColor(
            when (state.mutualAuthStatus) {
                MutualAuthStatus.VERIFIED -> colorOk
                MutualAuthStatus.IN_PROGRESS -> colorWarn
                MutualAuthStatus.FAILED -> colorDanger
                MutualAuthStatus.NONE -> colorWarn
            }
        )

        binding.tvBtDetail.text = getString(
            R.string.bt_detail_seq,
            state.statusDetail,
            state.lastTxSeq,
            state.lastRxSeq
        )
        binding.tvLastFrameLog.text = state.lastFrameLog

        val hbMs = viewModel.powerMetrics.value.heartbeatIntervalMs
        val linkActiveOk = state.heartbeatActive && !state.failSafeActivado
        val hbColor = if (linkActiveOk) colorOk else colorDanger
        binding.viewHeartbeatDot.backgroundTintList = ColorStateList.valueOf(hbColor)
        binding.viewHeartbeatDot.alpha = when {
            !state.heartbeatActive -> 0.45f
            state.heartbeatPulseToggle -> 1.0f
            else -> 0.35f
        }
        binding.tvHeartbeatStatus.text = when {
            state.connectionStatus == ConnectionStatus.RECONNECTING -> "Reconectando…"
            state.heartbeatActive -> "HB ${hbMs}ms OK"
            else -> "HB detenido"
        }
        binding.tvHeartbeatStatus.setTextColor(hbColor)

        // Botones de prueba y reinicio Fail-Safe (habilitados con AES-128 verificado)
        val isConsoleVerified = state.operatingMode == OperatingMode.CONSOLE_OPERATOR &&
            state.connectionStatus == ConnectionStatus.CONNECTED &&
            state.mutualAuthStatus == MutualAuthStatus.VERIFIED
        binding.btnTestFailSafe.visibility = if (isConsoleVerified) View.VISIBLE else View.GONE
        binding.btnResetFailSafe.visibility =
            if (state.failSafeActivado && state.operatingMode == OperatingMode.CONSOLE_OPERATOR) {
                View.VISIBLE
            } else {
                View.GONE
            }

        // Tarjeta simulador (solo en Modo Nodo Vehículo)
        val isNodeMode = state.operatingMode == OperatingMode.VEHICLE_NODE_SIMULATOR
        binding.cardVehicleSimulator.visibility = if (isNodeMode) View.VISIBLE else View.GONE
        if (isNodeMode) {
            binding.tvSimDistanceLabel.text =
                getString(R.string.simulator_distance_label, state.distanciaCm)
            val clamped = state.distanciaCm.coerceIn(5, 100).toFloat()
            if (binding.sliderSimDistance.value != clamped) {
                binding.sliderSimDistance.value = clamped
            }
        }

        // Sensor HC-SR04 (alerta buzzer <= 30 cm, corte automático Fail-Safe <= 20 cm en reversa)
        val isObstacleNear = state.hasLiveSensorReading &&
            state.distanciaCm <= BluetoothSppRepository.OT_INTERLOCK_DISTANCE_CM
        if (!state.hasLiveSensorReading) {
            binding.tvDistanceCm.text = getString(R.string.sensor_waiting_hc05)
            binding.tvDistanceCm.setTextColor(colorWarn)
            binding.progressDistance.progress = 0
            binding.progressDistance.setIndicatorColor(colorWarn)
        } else if (state.distanciaCm >= BluetoothSppRepository.MAX_SENSOR_DISTANCE_CM) {
            binding.tvDistanceCm.text = getString(R.string.sensor_no_echo)
            binding.tvDistanceCm.setTextColor(colorOk)
            binding.progressDistance.progress = 100
            binding.progressDistance.setIndicatorColor(colorOk)
        } else {
            val sensorColor = when {
                isObstacleNear -> colorDanger
                state.distanciaCm <= BluetoothSppRepository.BUZZER_ALERT_DISTANCE_CM -> colorWarn
                else -> colorOk
            }
            binding.tvDistanceCm.text = getString(R.string.sensor_distance_cm, state.distanciaCm)
            binding.tvDistanceCm.setTextColor(sensorColor)
            binding.progressDistance.progress = state.distanciaCm.coerceIn(0, 100)
            binding.progressDistance.setIndicatorColor(sensorColor)
        }

        // Telemetría en vivo
        val pwmPct = ((state.velocidadPwm / 255.0) * 100.0).toInt().coerceIn(0, 100)
        binding.tvTelemetryPwm.text =
            getString(R.string.telemetry_pwm_percent, state.velocidadPwm, pwmPct)
        binding.tvTelemetryFailSafe.text = if (state.failSafeActivado) {
            getString(R.string.telemetry_failsafe_triggered)
        } else {
            getString(R.string.telemetry_failsafe_ok_watchdog)
        }
        binding.tvTelemetryMotor.text = state.estadoMotor
        binding.tvTelemetryMode.text = state.modoConduccion
        binding.tvTelemetryFailSafe.setTextColor(if (state.failSafeActivado) colorDanger else colorOk)

        // Telemetría energética y Buffer Offline del Arduino Uno (MCU)
        if (state.hasMcuPowerTelemetry) {
            val mcuModeLabel = if (state.mcuEcoActive) "MCU Eco ACTIVO" else "MCU Normal"
            binding.tvMcuPower.text = getString(
                R.string.power_mcu_value,
                state.mcuVccMv,
                state.mcuCurrentMa,
                state.mcuPowerMw,
                mcuModeLabel
            )
            binding.tvMcuPower.setTextColor(if (state.mcuVccMv in 1..4400) colorDanger else colorOk)
        } else {
            binding.tvMcuPower.text = getString(R.string.power_mcu_waiting)
            binding.tvMcuPower.setTextColor(colorWarn)
        }
        binding.tvMcuBufferStatus.text = getString(
            R.string.power_buffer_value,
            state.mcuBufferPending,
            state.mcuBufferSyncedTotal
        )

        // Alertas OT / Proximidad
        val hasAlert = state.failSafeActivado ||
            isObstacleNear ||
            !state.alertaOt.equals(Telemetria.ALERTA_OK, ignoreCase = true)
        binding.tvOtAlertText.text = state.alertaOt
        binding.tvOtAlertText.setTextColor(if (hasAlert) colorDanger else colorOk)
        binding.cardOtAlert.strokeColor = if (hasAlert) colorDanger else colorOk
    }

    override fun onDestroyView() {
        super.onDestroyView()
        _binding = null
    }
}
