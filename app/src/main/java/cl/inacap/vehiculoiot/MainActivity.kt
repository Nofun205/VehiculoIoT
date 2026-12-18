package cl.inacap.vehiculoiot

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.text.InputType
import android.view.View
import android.widget.EditText
import android.widget.FrameLayout
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.fragment.app.Fragment
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import cl.inacap.vehiculoiot.bluetooth.ConnectionStatus
import cl.inacap.vehiculoiot.bluetooth.OperatingMode
import cl.inacap.vehiculoiot.bluetooth.VehicleLiveState
import cl.inacap.vehiculoiot.databinding.ActivityMainBinding
import cl.inacap.vehiculoiot.ui.VehicleSharedViewModel
import cl.inacap.vehiculoiot.ui.actuator.ActuatorFragment
import cl.inacap.vehiculoiot.ui.monitor.MonitorFragment
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.snackbar.Snackbar
import kotlinx.coroutines.launch

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private val viewModel: VehicleSharedViewModel by viewModels()

    private var pendingBluetoothAction: (() -> Unit)? = null
    private var isSyncingModeToggle = false
    private var lastWifiHost: String = ""

    private val bluetoothPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { results ->
        val allGranted = results.values.all { it }
        if (allGranted) {
            pendingBluetoothAction?.invoke()
        } else {
            showSnackbar(getString(R.string.bt_permissions_required))
        }
        pendingBluetoothAction = null
    }

    private val enableBluetoothLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) {
        if (viewModel.isBluetoothEnabled()) {
            pendingBluetoothAction?.invoke()
        } else {
            showSnackbar(getString(R.string.bt_enable_prompt))
        }
        pendingBluetoothAction = null
    }

    private val discoverableLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode > 0) {
            showSnackbar("Dispositivo visible por Bluetooth durante ${result.resultCode} s.")
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        setupWindowInsets()
        setupTopBarAndModeSelector()
        setupBottomNavigation(savedInstanceState == null)
        observeViewModel()
    }

    private fun setupWindowInsets() {
        ViewCompat.setOnApplyWindowInsetsListener(binding.main) { view, insets ->
            val systemBars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            view.setPadding(systemBars.left, systemBars.top, systemBars.right, 0)
            binding.bottomNavigation.setPadding(0, 0, 0, systemBars.bottom)
            insets
        }
    }

    private fun setupTopBarAndModeSelector() {
        binding.topAppBar.subtitle = viewModel.getOperatorDisplayName()

        binding.btnCerrarSesion.setOnClickListener {
            viewModel.logoutAndRelease()
            val intent = Intent(this, LoginActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK
            }
            startActivity(intent)
            finish()
        }

        binding.toggleModeGroup.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked || isSyncingModeToggle) return@addOnButtonCheckedListener
            when (checkedId) {
                R.id.btnModeConsole -> viewModel.setOperatingMode(OperatingMode.CONSOLE_OPERATOR)
                R.id.btnModeVehicleNode -> viewModel.setOperatingMode(OperatingMode.VEHICLE_NODE_SIMULATOR)
            }
        }

        binding.btnBluetoothPrimary.setOnClickListener {
            val state = viewModel.liveState.value
            if (state.connectionStatus == ConnectionStatus.CONNECTED ||
                state.connectionStatus == ConnectionStatus.CONNECTING ||
                state.connectionStatus == ConnectionStatus.RECONNECTING ||
                state.connectionStatus == ConnectionStatus.LISTENING
            ) {
                viewModel.disconnect()
                return@setOnClickListener
            }

            ensureBluetoothReady {
                if (state.operatingMode == OperatingMode.CONSOLE_OPERATOR) {
                    showPairedDevicesDialog()
                } else {
                    viewModel.startVehicleNodeServer()
                }
            }
        }

        binding.btnDiscoverable.setOnClickListener {
            ensureBluetoothReady {
                val intent = Intent(BluetoothAdapter.ACTION_REQUEST_DISCOVERABLE).apply {
                    putExtra(BluetoothAdapter.EXTRA_DISCOVERABLE_DURATION, 300)
                }
                discoverableLauncher.launch(intent)
            }
        }

        binding.btnWifiAction.setOnClickListener {
            val state = viewModel.liveState.value
            if (state.operatingMode == OperatingMode.CONSOLE_OPERATOR) {
                showWifiConnectDialog()
            } else {
                viewModel.startWifiVehicleNodeServer()
                val ip = viewModel.getLocalIpv4Address() ?: "sin IP Wi-Fi"
                showSnackbar("Servidor Wi-Fi TCP activo en $ip:8888")
            }
        }
    }

    private fun setupBottomNavigation(isFirstCreation: Boolean) {
        if (isFirstCreation) {
            switchFragment(TAG_MONITOR) { MonitorFragment() }
        }

        binding.bottomNavigation.setOnItemSelectedListener { item ->
            when (item.itemId) {
                R.id.nav_monitor -> {
                    switchFragment(TAG_MONITOR) { MonitorFragment() }
                    true
                }

                R.id.nav_actuator -> {
                    switchFragment(TAG_ACTUATOR) { ActuatorFragment() }
                    true
                }

                else -> false
            }
        }
    }

    /**
     * Cambia entre MonitorFragment y ActuatorFragment usando show/hide
     * mientras ambos comparten VehicleSharedViewModel para mantener vivo el socket SPP.
     */
    private fun switchFragment(tag: String, factory: () -> Fragment) {
        val fm = supportFragmentManager
        val transaction = fm.beginTransaction()

        val existingMonitor = fm.findFragmentByTag(TAG_MONITOR)
        val existingActuator = fm.findFragmentByTag(TAG_ACTUATOR)

        if (existingMonitor != null && tag != TAG_MONITOR) transaction.hide(existingMonitor)
        if (existingActuator != null && tag != TAG_ACTUATOR) transaction.hide(existingActuator)

        val target = fm.findFragmentByTag(tag)
        if (target == null) {
            transaction.add(R.id.fragmentContainer, factory(), tag)
        } else {
            transaction.show(target)
        }
        transaction.commit()
    }

    private fun observeViewModel() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    viewModel.liveState.collect { state ->
                        renderHeaderState(state)
                    }
                }
                launch {
                    viewModel.uiMessage.collect { msg ->
                        if (!msg.isNullOrBlank()) {
                            showSnackbar(msg)
                            viewModel.clearUiMessage()
                        }
                    }
                }
            }
        }
    }

    private fun renderHeaderState(state: VehicleLiveState) {
        isSyncingModeToggle = true
        try {
            val targetBtn = if (state.operatingMode == OperatingMode.CONSOLE_OPERATOR) {
                R.id.btnModeConsole
            } else {
                R.id.btnModeVehicleNode
            }
            if (binding.toggleModeGroup.checkedButtonId != targetBtn) {
                binding.toggleModeGroup.check(targetBtn)
            }
        } finally {
            isSyncingModeToggle = false
        }

        val isActive = state.connectionStatus == ConnectionStatus.CONNECTED ||
            state.connectionStatus == ConnectionStatus.CONNECTING ||
            state.connectionStatus == ConnectionStatus.RECONNECTING ||
            state.connectionStatus == ConnectionStatus.LISTENING

        binding.btnBluetoothPrimary.text = when {
            isActive -> getString(R.string.btn_bt_disconnect)
            state.operatingMode == OperatingMode.CONSOLE_OPERATOR -> getString(R.string.btn_bt_connect)
            else -> getString(R.string.btn_bt_listen)
        }

        binding.btnWifiAction.visibility = if (isActive) View.GONE else View.VISIBLE

        binding.btnDiscoverable.visibility =
            if (!isActive && state.operatingMode == OperatingMode.VEHICLE_NODE_SIMULATOR) {
                View.VISIBLE
            } else {
                View.GONE
            }
    }

    private fun showWifiConnectDialog() {
        val input = EditText(this).apply {
            hint = getString(R.string.wifi_dialog_hint)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            setText(lastWifiHost)
            setSelection(text.length)
        }
        val container = FrameLayout(this).apply {
            val pad = (20 * resources.displayMetrics.density).toInt()
            setPadding(pad, pad / 2, pad, 0)
            addView(input)
        }

        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.wifi_dialog_title)
            .setMessage(R.string.wifi_dialog_message)
            .setView(container)
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(R.string.wifi_dialog_connect) { _, _ ->
                val raw = input.text?.toString()?.trim().orEmpty()
                if (raw.isBlank()) {
                    showSnackbar("Ingresa una IP válida (ej: 192.168.1.25).")
                    return@setPositiveButton
                }
                val parts = raw.split(":")
                val host = parts[0].trim()
                val port = parts.getOrNull(1)?.toIntOrNull() ?: 8888
                lastWifiHost = raw
                viewModel.connectToWifiHost(host, port)
            }
            .show()
    }

    private fun ensureBluetoothReady(onReady: () -> Unit) {
        if (!viewModel.isBluetoothSupported()) {
            showSnackbar(getString(R.string.bt_not_supported))
            return
        }

        val requiredPermissions = getRequiredBluetoothPermissions()
        val missingPermissions = requiredPermissions.filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missingPermissions.isNotEmpty()) {
            pendingBluetoothAction = { ensureBluetoothReady(onReady) }
            bluetoothPermissionLauncher.launch(missingPermissions.toTypedArray())
            return
        }

        if (!viewModel.isBluetoothEnabled()) {
            pendingBluetoothAction = onReady
            enableBluetoothLauncher.launch(Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE))
            return
        }

        onReady()
    }

    private fun getRequiredBluetoothPermissions(): List<String> {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            listOf(
                Manifest.permission.BLUETOOTH_CONNECT,
                Manifest.permission.BLUETOOTH_SCAN,
                Manifest.permission.BLUETOOTH_ADVERTISE
            )
        } else {
            listOf(Manifest.permission.ACCESS_FINE_LOCATION)
        }
    }

    @SuppressLint("MissingPermission")
    private fun showPairedDevicesDialog() {
        val pairedDevices = viewModel.getPairedDevices()
        if (pairedDevices.isEmpty()) {
            showSnackbar(getString(R.string.bt_no_paired_devices))
            return
        }

        val labels = pairedDevices.map { device ->
            val name = device.name ?: "Dispositivo sin nombre"
            "$name\n${device.address}"
        }.toTypedArray()

        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.bt_select_device_title)
            .setItems(labels) { _, which ->
                viewModel.connectToDevice(pairedDevices[which])
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun showSnackbar(message: String) {
        Snackbar.make(binding.root, message, Snackbar.LENGTH_SHORT)
            .setAnchorView(binding.bottomNavigation)
            .show()
    }

    companion object {
        private const val TAG_MONITOR = "fragment_monitor"
        private const val TAG_ACTUATOR = "fragment_actuator"
    }
}
