package cl.inacap.vehiculoiot.ui.actuator

import android.annotation.SuppressLint
import android.os.Bundle
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import androidx.fragment.app.Fragment
import androidx.fragment.app.activityViewModels
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import cl.inacap.vehiculoiot.R
import cl.inacap.vehiculoiot.bluetooth.OperatingMode
import cl.inacap.vehiculoiot.bluetooth.VehicleLiveState
import cl.inacap.vehiculoiot.databinding.FragmentActuatorBinding
import cl.inacap.vehiculoiot.model.Telemetria
import cl.inacap.vehiculoiot.security.ProtocolFrame
import cl.inacap.vehiculoiot.ui.VehicleSharedViewModel
import com.google.android.material.button.MaterialButton
import kotlinx.coroutines.launch

class ActuatorFragment : Fragment() {

    private var _binding: FragmentActuatorBinding? = null
    private val binding get() = _binding!!

    private val viewModel: VehicleSharedViewModel by activityViewModels()
    private var isSyncingUi = false

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = FragmentActuatorBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        setupControls()
        observeViewModel()
    }

    private fun setupControls() {
        binding.switchEnableMotors.setOnCheckedChangeListener { _, isChecked ->
            if (!isSyncingUi) {
                viewModel.setMotorsEnabled(isChecked)
            }
        }

        binding.rgDrivingMode.setOnCheckedChangeListener { _, checkedId ->
            if (!isSyncingUi) {
                val modo = if (checkedId == R.id.rbManual) {
                    Telemetria.MODO_MANUAL
                } else {
                    Telemetria.MODO_ASISTIDO
                }
                viewModel.setDrivingMode(modo)
            }
        }

        binding.sliderPwm.addOnChangeListener { _, value, fromUser ->
            val percent = value.toInt()
            updatePwmLabel(percent)
            if (fromUser) {
                viewModel.setPwmSliderPercent(percent)
            }
        }

        // Comportamiento press-and-hold en el D-Pad: al soltar envía detención automática (STP)
        bindPressAndHold(binding.btnForward, ProtocolFrame.CMD_FORWARD)
        bindPressAndHold(binding.btnBackward, ProtocolFrame.CMD_BACKWARD)
        bindPressAndHold(binding.btnLeft, ProtocolFrame.CMD_LEFT)
        bindPressAndHold(binding.btnRight, ProtocolFrame.CMD_RIGHT)

        binding.btnStop.setOnClickListener {
            viewModel.sendDriveCommand(ProtocolFrame.CMD_STOP)
        }

        binding.btnEmergencyStop.setOnClickListener {
            viewModel.triggerEmergencyStop()
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun bindPressAndHold(button: MaterialButton, cmd: String) {
        button.setOnTouchListener { v, event ->
            if (!v.isEnabled) return@setOnTouchListener false
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    v.parent?.requestDisallowInterceptTouchEvent(true)
                    v.isPressed = true
                    viewModel.sendDriveCommand(cmd)
                    true
                }

                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    v.parent?.requestDisallowInterceptTouchEvent(false)
                    v.isPressed = false
                    viewModel.sendDriveCommand(ProtocolFrame.CMD_STOP)
                    if (event.action == MotionEvent.ACTION_UP) {
                        v.performClick()
                    }
                    true
                }

                else -> false
            }
        }
    }

    private fun observeViewModel() {
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                viewModel.liveState.collect { state ->
                    renderState(state)
                }
            }
        }
    }

    private fun renderState(state: VehicleLiveState) {
        isSyncingUi = true
        try {
            val isConsole = state.operatingMode == OperatingMode.CONSOLE_OPERATOR
            binding.tvVehicleNodeNotice.visibility = if (isConsole) View.GONE else View.VISIBLE

            binding.switchEnableMotors.isEnabled = isConsole && !state.failSafeActivado
            if (binding.switchEnableMotors.isChecked != state.motoresHabilitados) {
                binding.switchEnableMotors.isChecked = state.motoresHabilitados
            }

            binding.rbAsistido.isEnabled = isConsole
            binding.rbManual.isEnabled = isConsole
            val targetRadioId = if (state.modoConduccion == Telemetria.MODO_MANUAL) {
                R.id.rbManual
            } else {
                R.id.rbAsistido
            }
            if (binding.rgDrivingMode.checkedRadioButtonId != targetRadioId) {
                binding.rgDrivingMode.check(targetRadioId)
            }

            binding.sliderPwm.isEnabled = isConsole
            val sliderFloat = state.pwmSliderPercent.toFloat().coerceIn(0f, 100f)
            if (binding.sliderPwm.value != sliderFloat) {
                binding.sliderPwm.value = sliderFloat
            }
            updatePwmLabel(state.pwmSliderPercent)

            val canDrive = isConsole && state.motoresHabilitados && !state.failSafeActivado
            val forwardBlockedByOt = state.modoConduccion == Telemetria.MODO_ASISTIDO &&
                state.distanciaCm < 15

            binding.btnForward.isEnabled = canDrive && !forwardBlockedByOt
            binding.btnBackward.isEnabled = canDrive
            binding.btnLeft.isEnabled = canDrive
            binding.btnRight.isEnabled = canDrive
            binding.btnStop.isEnabled = isConsole
            binding.btnEmergencyStop.isEnabled = isConsole

            val otNote = if (forwardBlockedByOt) " • AVANCE BLOQUEADO (<15 cm)" else ""
            binding.tvActuatorLiveStatus.text =
                "Distancia: ${state.distanciaCm} cm • Motor: ${state.estadoMotor}$otNote"
        } finally {
            isSyncingUi = false
        }
    }

    private fun updatePwmLabel(percent: Int) {
        val pwm255 = ((percent / 100.0) * 255.0).toInt().coerceIn(0, 255)
        binding.tvPwmValue.text = "$percent% (PWM $pwm255)"
    }

    override fun onDestroyView() {
        super.onDestroyView()
        _binding = null
    }
}
