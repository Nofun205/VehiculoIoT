package cl.inacap.vehiculoiot.ui

import android.app.Application
import android.bluetooth.BluetoothDevice
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import cl.inacap.vehiculoiot.bluetooth.BluetoothSppRepository
import cl.inacap.vehiculoiot.bluetooth.OperatingMode
import cl.inacap.vehiculoiot.bluetooth.VehicleLiveState
import cl.inacap.vehiculoiot.model.Telemetria
import cl.inacap.vehiculoiot.security.SecureSessionManager
import com.google.firebase.Firebase
import com.google.firebase.Timestamp
import com.google.firebase.auth.auth
import com.google.firebase.firestore.ListenerRegistration
import com.google.firebase.firestore.Query
import com.google.firebase.firestore.firestore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * ViewModel compartido entre MainActivity, MonitorFragment y ActuatorFragment.
 * Mantiene vivo el socket Bluetooth SPP al cambiar entre pestañas y gestiona
 * el guardado y lectura en tiempo real de telemetría en Cloud Firestore.
 */
class VehicleSharedViewModel(application: Application) : AndroidViewModel(application) {

    private val repository = BluetoothSppRepository(application)
    private val sessionManager = SecureSessionManager(application)
    private val firestore = Firebase.firestore

    val liveState: StateFlow<VehicleLiveState> = repository.state

    private val _telemetryHistory = MutableStateFlow<List<Telemetria>>(emptyList())
    val telemetryHistory: StateFlow<List<Telemetria>> = _telemetryHistory.asStateFlow()

    private val _uiMessage = MutableStateFlow<String?>(null)
    val uiMessage: StateFlow<String?> = _uiMessage.asStateFlow()

    private var historyListener: ListenerRegistration? = null
    private var lastFirestoreWriteMs: Long = 0L

    init {
        repository.onTelemetryUpdate = { state, isCritical ->
            persistTelemetryIfNeeded(state, isCritical)
        }
        startFirestoreHistoryListener()
    }

    fun getOperatorDisplayName(): String {
        val nombre = sessionManager.getNombre().orEmpty().ifBlank { "Operador" }
        val email = sessionManager.getEmail().orEmpty()
        return if (email.isNotBlank()) "$nombre ($email)" else nombre
    }

    fun isBluetoothSupported(): Boolean = repository.isBluetoothSupported()

    fun isBluetoothEnabled(): Boolean = repository.isBluetoothEnabled()

    fun getPairedDevices(): List<BluetoothDevice> = repository.getPairedDevices()

    fun setOperatingMode(mode: OperatingMode) {
        repository.setOperatingMode(mode)
    }

    fun connectToDevice(device: BluetoothDevice) {
        repository.connectToDevice(device)
    }

    fun connectToWifiHost(host: String, port: Int = BluetoothSppRepository.WIFI_TCP_PORT) {
        repository.connectToWifiHost(host, port)
    }

    fun startVehicleNodeServer() {
        repository.startVehicleNodeServer()
    }

    fun startWifiVehicleNodeServer() {
        repository.startWifiVehicleNodeServer()
    }

    fun getLocalIpv4Address(): String? = repository.getLocalIpv4Address()

    fun disconnect() {
        repository.disconnect()
    }

    fun setMotorsEnabled(enabled: Boolean) {
        repository.setMotorsEnabled(enabled)
    }

    fun setDrivingMode(modo: String) {
        repository.setDrivingMode(modo)
    }

    fun setPwmSliderPercent(percent: Int) {
        repository.setPwmSliderPercent(percent)
    }

    fun sendDriveCommand(cmd: String) {
        val warning = repository.sendDriveCommand(cmd)
        if (!warning.isNullOrBlank()) {
            _uiMessage.value = warning
        }
    }

    fun triggerEmergencyStop() {
        repository.triggerEmergencyStop()
        _uiMessage.value = "PARADA DE EMERGENCIA enviada (PWM = 0)"
    }

    fun resetFailSafeSession() {
        repository.resetFailSafeSession()
        _uiMessage.value = "Solicitud de reinicio Fail-Safe enviada."
    }

    fun togglePauseHeartbeatForTest(): Boolean {
        val paused = repository.togglePauseHeartbeatForTest()
        _uiMessage.value = if (paused) {
            "Heartbeat pausado (prueba Fail-Safe >1000 ms)…"
        } else {
            "Heartbeat reanudado (400 ms)."
        }
        return paused
    }

    fun setSimulatedSensorDistanceCm(distanceCm: Int) {
        repository.setSimulatedSensorDistanceCm(distanceCm)
    }

    fun clearUiMessage() {
        _uiMessage.value = null
    }

    private fun persistTelemetryIfNeeded(state: VehicleLiveState, isCritical: Boolean) {
        if (state.operatingMode != OperatingMode.CONSOLE_OPERATOR) return
        val now = System.currentTimeMillis()
        if (!isCritical && (now - lastFirestoreWriteMs) < FIRESTORE_THROTTLE_MS) return
        lastFirestoreWriteMs = now

        val uid = Firebase.auth.currentUser?.uid ?: sessionManager.getUid().orEmpty()
        if (uid.isBlank()) return

        val record = Telemetria(
            timestamp = Timestamp.now(),
            operadorUid = uid,
            distanciaCm = state.distanciaCm,
            velocidadPwm = state.velocidadPwm,
            estadoMotor = state.estadoMotor,
            modoConduccion = state.modoConduccion,
            alertaOt = state.alertaOt,
            failSafeActivado = state.failSafeActivado
        )

        viewModelScope.launch(Dispatchers.IO) {
            firestore.collection(Telemetria.COLLECTION)
                .add(record.toFirestoreMap())
        }
    }

    private fun startFirestoreHistoryListener() {
        historyListener?.remove()
        historyListener = firestore.collection(Telemetria.COLLECTION)
            .orderBy(Telemetria.FIELD_TIMESTAMP, Query.Direction.DESCENDING)
            .limit(20)
            .addSnapshotListener { snapshots, error ->
                if (error != null || snapshots == null) return@addSnapshotListener
                val items = snapshots.documents.mapNotNull { doc ->
                    val parsed = doc.toObject(Telemetria::class.java)
                    parsed?.copy(id = doc.id)
                }
                _telemetryHistory.value = items
            }
    }

    fun logoutAndRelease() {
        historyListener?.remove()
        repository.disconnect()
        Firebase.auth.signOut()
        sessionManager.clearSession()
    }

    override fun onCleared() {
        historyListener?.remove()
        repository.release()
        super.onCleared()
    }

    companion object {
        private const val FIRESTORE_THROTTLE_MS = 2000L
    }
}
