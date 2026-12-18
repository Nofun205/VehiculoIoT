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
import cl.inacap.vehiculoiot.bluetooth.BluetoothSppRepository
import cl.inacap.vehiculoiot.bluetooth.LinkProtocol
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

        binding.switchHoldToMove.setOnCheckedChangeListener { _, isChecked ->
            if (!isSyncingUi) {
                viewModel.setHoldToMove(isChecked)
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

        // Soporta modo continuo (por defecto para motores 28BYJ-48 a 10 RPM) o mantener presionado
        bindDirectionalControl(binding.btnForward, ProtocolFrame.CMD_FORWARD)
        bindDirectionalControl(binding.btnBackward, ProtocolFrame.CMD_BACKWARD)
        bindDirectionalControl(binding.btnLeft, ProtocolFrame.CMD_LEFT)
        bindDirectionalControl(binding.btnRight, ProtocolFrame.CMD_RIGHT)

        binding.btnStop.setOnClickListener {
            viewModel.sendDriveCommand(ProtocolFrame.CMD_STOP)
        }

        binding.btnEmergencyStop.setOnClickListener {
            viewModel.triggerEmergencyStop()
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun bindDirectionalControl(button: MaterialButton, cmd: String) {
        button.setOnTouchListener { v, event ->
            if (!v.isEnabled) return@setOnTouchListener false
            val holdToMove = viewModel.liveState.value.holdToMove
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    if (holdToMove) {
                        v.parent?.requestDisallowInterceptTouchEvent(true)
                    }
                    v.isPressed = true
                    viewModel.sendDriveCommand(cmd)
                    true
                }

                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    v.parent?.requestDisallowInterceptTouchEvent(false)
                    v.isPressed = false
                    if (holdToMove) {
                        viewModel.sendDriveCommand(ProtocolFrame.CMD_STOP)
                    }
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
            val isPlainArduino = state.linkProtocol == LinkProtocol.ARDUINO_HC05_PLAIN

            binding.tvVehicleNodeNotice.visibility = if (isConsole) View.GONE else View.VISIBLE

            binding.switchEnableMotors.isEnabled = isConsole && !state.failSafeActivado
            if (binding.switchEnableMotors.isChecked != state.motoresHabilitados) {
                binding.switchEnableMotors.isChecked = state.motoresHabilitados
            }

            binding.switchHoldToMove.isEnabled = isConsole
            if (binding.switchHoldToMove.isChecked != state.holdToMove) {
                binding.switchHoldToMove.isChecked = state.holdToMove
            }

            // En modo Arduino HC-05 el umbral de 20 cm en reversa y los 10 RPM son fijos en el sketch
            binding.cardDrivingMode.visibility = if (isPlainArduino) View.GONE else View.VISIBLE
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

            if (isPlainArduino) {
                binding.sliderPwm.visibility = View.GONE
                binding.tvArduinoSpeedInfo.visibility = View.VISIBLE
                binding.tvPwmValue.text = getString(
                    R.string.actuator_fixed_rpm_value,
                    BluetoothSppRepository.STEPPER_RPM
                )
            } else {
                binding.sliderPwm.visibility = View.VISIBLE
                binding.tvArduinoSpeedInfo.visibility = View.GONE
                binding.sliderPwm.isEnabled = isConsole
                val sliderFloat = state.pwmSliderPercent.toFloat().coerceIn(0f, 100f)
                if (binding.sliderPwm.value != sliderFloat) {
                    binding.sliderPwm.value = sliderFloat
                }
                updatePwmLabel(state.pwmSliderPercent)
            }

            // En el sketch Arduino solo existen 'F', 'B' y 'S' (ambos motores giran juntos)
            val turnVisibility = if (isPlainArduino) View.GONE else View.VISIBLE
            binding.btnLeft.visibility = turnVisibility
            binding.btnRight.visibility = turnVisibility

            val canDrive = isConsole && state.motoresHabilitados && !state.failSafeActivado
            val reverseBlockedByOt = state.hasLiveSensorReading &&
                state.modoConduccion == Telemetria.MODO_ASISTIDO &&
                state.distanciaCm <= BluetoothSppRepository.OT_INTERLOCK_DISTANCE_CM

            binding.btnForward.isEnabled = canDrive
            binding.btnBackward.isEnabled = canDrive && !reverseBlockedByOt
            binding.btnLeft.isEnabled = canDrive && !isPlainArduino
            binding.btnRight.isEnabled = canDrive && !isPlainArduino
            binding.btnStop.isEnabled = isConsole
            binding.btnEmergencyStop.isEnabled = isConsole

            val otNote = if (reverseBlockedByOt) " • REVERSA BLOQUEADA (≤ 20 cm)" else ""
            binding.tvActuatorLiveStatus.text = if (isPlainArduino && !state.hasLiveSensorReading) {
                getString(R.string.actuator_live_status_arduino_no_sensor, state.estadoMotor)
            } else {
                getString(
                    R.string.actuator_live_status_default,
                    state.distanciaCm,
                    state.estadoMotor,
                    otNote
                )
            }
        } finally {
            isSyncingUi = false
        }
    }

    private fun updatePwmLabel(percent: Int) {
        val pwm255 = ((percent / 100.0) * 255.0).toInt().coerceIn(0, 255)
        binding.tvPwmValue.text = getString(R.string.actuator_pwm_value, percent, pwm255)
    }

    override fun onDestroyView() {
        super.onDestroyView()
        _binding = null
    }
}
