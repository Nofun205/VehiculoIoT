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
import cl.inacap.vehiculoiot.bluetooth.ConnectionStatus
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
                        binding.tvHistoryEmpty.visibility =
                            if (history.isEmpty()) View.VISIBLE else View.GONE
                    }
                }
            }
        }
    }

    private fun renderLiveState(state: VehicleLiveState) {
        val ctx = requireContext()
        val colorOk = ContextCompat.getColor(ctx, R.color.status_ok)
        val colorWarn = ContextCompat.getColor(ctx, R.color.status_warning)
        val colorDanger = ContextCompat.getColor(ctx, R.color.status_danger)

        // Estado Bluetooth + Heartbeat 400 ms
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

        binding.tvBtDetail.text =
            "${state.statusDetail} • TX #${state.lastTxSeq} | RX #${state.lastRxSeq}"
        binding.tvLastFrameLog.text = state.lastFrameLog

        val hbColor = if (state.heartbeatActive && !state.failSafeActivado) colorOk else colorDanger
        binding.viewHeartbeatDot.backgroundTintList = ColorStateList.valueOf(hbColor)
        binding.viewHeartbeatDot.alpha = when {
            !state.heartbeatActive -> 0.45f
            state.heartbeatPulseToggle -> 1.0f
            else -> 0.35f
        }
        binding.tvHeartbeatStatus.text = if (state.heartbeatActive) {
            "Heartbeat 400 ms OK"
        } else {
            "Heartbeat detenido"
        }
        binding.tvHeartbeatStatus.setTextColor(hbColor)

        // Botones de prueba y reinicio Fail-Safe
        val isConsoleConnected = state.operatingMode == OperatingMode.CONSOLE_OPERATOR &&
            state.connectionStatus == ConnectionStatus.CONNECTED
        binding.btnTestFailSafe.visibility = if (isConsoleConnected) View.VISIBLE else View.GONE
        binding.btnResetFailSafe.visibility =
            if (state.failSafeActivado && state.operatingMode == OperatingMode.CONSOLE_OPERATOR) {
                View.VISIBLE
            } else {
                View.GONE
            }

        // Tarjeta simulador HC-SR04 (solo en Modo Nodo Vehículo)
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

        // Sensor HC-SR04 (verde normal, rojo si < 15 cm)
        val isObstacleNear = state.distanciaCm < 15
        val sensorColor = if (isObstacleNear) colorDanger else colorOk
        binding.tvDistanceCm.text = "${state.distanciaCm} cm"
        binding.tvDistanceCm.setTextColor(sensorColor)
        binding.progressDistance.progress = state.distanciaCm.coerceIn(0, 100)
        binding.progressDistance.setIndicatorColor(sensorColor)

        // Telemetría en vivo
        val pwmPct = ((state.velocidadPwm / 255.0) * 100.0).toInt().coerceIn(0, 100)
        binding.tvTelemetryPwm.text = "${state.velocidadPwm} ($pwmPct%)"
        binding.tvTelemetryMotor.text = state.estadoMotor
        binding.tvTelemetryMode.text = state.modoConduccion
        binding.tvTelemetryFailSafe.text = if (state.failSafeActivado) {
            "ACTIVADO (Corte PWM=0)"
        } else {
            "OK (Watchdog 1000 ms)"
        }
        binding.tvTelemetryFailSafe.setTextColor(if (state.failSafeActivado) colorDanger else colorOk)

        // Alertas OT / ISO 27400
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
