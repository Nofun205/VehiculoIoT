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
import cl.inacap.vehiculoiot.bluetooth.LinkProtocol
import cl.inacap.vehiculoiot.bluetooth.OperatingMode
import cl.inacap.vehiculoiot.bluetooth.VehicleLiveState
import cl.inacap.vehiculoiot.databinding.FragmentMonitorBinding
import cl.inacap.vehiculoiot.model.Telemetria
import cl.inacap.vehiculoiot.ui.VehicleSharedViewModel
import kotlinx.coroutines.launch

class MonitorFragment : Fragment() {

    private var _binding: FragmentMonitorBinding? = null
    private val binding get() = _binding!!

    private val viewModel: VehicleSharedViewModel by activityViewModels()
    private val historyAdapter = TelemetriaAdapter()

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

    private fun renderLiveState(state: VehicleLiveState) {
        val ctx = requireContext()
        val colorOk = ContextCompat.getColor(ctx, R.color.status_ok)
        val colorWarn = ContextCompat.getColor(ctx, R.color.status_warning)
        val colorDanger = ContextCompat.getColor(ctx, R.color.status_danger)
        val isPlainArduino = state.linkProtocol == LinkProtocol.ARDUINO_HC05_PLAIN

        // Estado Bluetooth / Enlace
        binding.tvBtStatus.text = when (state.connectionStatus) {
            ConnectionStatus.CONNECTED -> "Conectado: ${state.connectedDeviceName}"
            ConnectionStatus.CONNECTING -> "Conectando…"
            ConnectionStatus.LISTENING -> "Escuchando conexión…"
            ConnectionStatus.ERROR -> "Error de enlace"
            ConnectionStatus.DISCONNECTED -> "Desconectado"
        }
        val statusColor = when (state.connectionStatus) {
            ConnectionStatus.CONNECTED -> colorOk
            ConnectionStatus.CONNECTING, ConnectionStatus.LISTENING -> colorWarn
            ConnectionStatus.ERROR, ConnectionStatus.DISCONNECTED -> colorDanger
        }
        binding.tvBtStatus.setTextColor(statusColor)

        binding.tvBtDetail.text = if (isPlainArduino) {
            "${state.statusDetail}\nTX #${state.lastTxSeq} | RX Sensor #${state.lastRxSeq}"
        } else {
            "${state.statusDetail}\nTX #${state.lastTxSeq} | RX #${state.lastRxSeq}"
        }
        binding.tvLastFrameLog.text = state.lastFrameLog

        val linkActiveOk = state.heartbeatActive && !state.failSafeActivado
        val hbColor = if (linkActiveOk) colorOk else colorDanger
        binding.viewHeartbeatDot.backgroundTintList = ColorStateList.valueOf(hbColor)
        binding.viewHeartbeatDot.alpha = when {
            !state.heartbeatActive -> 0.45f
            isPlainArduino -> 1.0f
            state.heartbeatPulseToggle -> 1.0f
            else -> 0.35f
        }
        binding.tvHeartbeatStatus.text = when {
            isPlainArduino && linkActiveOk -> "HC-05 OK (F/B/S)"
            isPlainArduino -> "HC-05 desconectado"
            state.heartbeatActive -> "Heartbeat 400 ms OK"
            else -> "Heartbeat detenido"
        }
        binding.tvHeartbeatStatus.setTextColor(hbColor)

        // Botones de prueba y reinicio Fail-Safe (prueba Heartbeat solo en protocolo AES-128)
        val isConsoleConnected = state.operatingMode == OperatingMode.CONSOLE_OPERATOR &&
            state.connectionStatus == ConnectionStatus.CONNECTED
        binding.btnTestFailSafe.visibility =
            if (isConsoleConnected && !isPlainArduino) View.VISIBLE else View.GONE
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

        // Sensor Grove Ultrasonic Ranger v2.0 (umbral <= 20 cm en reversa)
        val isObstacleNear = state.hasLiveSensorReading &&
            state.distanciaCm <= BluetoothSppRepository.OT_INTERLOCK_DISTANCE_CM
        if (isPlainArduino && !state.hasLiveSensorReading) {
            binding.tvDistanceCm.text = getString(R.string.sensor_waiting_hc05)
            binding.tvDistanceCm.setTextColor(colorWarn)
            binding.progressDistance.progress = 0
            binding.progressDistance.setIndicatorColor(colorWarn)
        } else if (isPlainArduino && state.distanciaCm >= BluetoothSppRepository.MAX_GROVE_DISTANCE_CM) {
            binding.tvDistanceCm.text = getString(R.string.sensor_no_echo)
            binding.tvDistanceCm.setTextColor(colorOk)
            binding.progressDistance.progress = 100
            binding.progressDistance.setIndicatorColor(colorOk)
        } else {
            val sensorColor = when {
                isObstacleNear -> colorDanger
                state.distanciaCm <= 60 -> colorWarn
                else -> colorOk
            }
            binding.tvDistanceCm.text = getString(R.string.sensor_distance_cm, state.distanciaCm)
            binding.tvDistanceCm.setTextColor(sensorColor)
            binding.progressDistance.progress = state.distanciaCm.coerceIn(0, 100)
            binding.progressDistance.setIndicatorColor(sensorColor)
        }

        // Telemetría en vivo
        if (isPlainArduino) {
            binding.tvTelemetryPwm.text = if (state.velocidadPwm > 0) {
                getString(R.string.telemetry_pwm_rpm_active, BluetoothSppRepository.STEPPER_RPM)
            } else {
                getString(R.string.telemetry_pwm_rpm_stopped)
            }
            binding.tvTelemetryFailSafe.text = if (state.failSafeActivado) {
                getString(R.string.telemetry_failsafe_link_lost)
            } else {
                getString(R.string.telemetry_failsafe_ok_reverse)
            }
        } else {
            val pwmPct = ((state.velocidadPwm / 255.0) * 100.0).toInt().coerceIn(0, 100)
            binding.tvTelemetryPwm.text =
                getString(R.string.telemetry_pwm_percent, state.velocidadPwm, pwmPct)
            binding.tvTelemetryFailSafe.text = if (state.failSafeActivado) {
                getString(R.string.telemetry_failsafe_triggered)
            } else {
                getString(R.string.telemetry_failsafe_ok_watchdog)
            }
        }
        binding.tvTelemetryMotor.text = state.estadoMotor
        binding.tvTelemetryMode.text = state.modoConduccion
        binding.tvTelemetryFailSafe.setTextColor(if (state.failSafeActivado) colorDanger else colorOk)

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
