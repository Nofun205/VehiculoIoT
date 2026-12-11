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
    private var lastPersistedSnapshot: PersistedSnapshot? = null

    private data class PersistedSnapshot(
        val distanciaCm: Int,
        val velocidadPwm: Int,
        val estadoMotor: String,
        val modoConduccion: String,
        val alertaOt: String,
        val failSafeActivado: Boolean
    )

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
        lastPersistedSnapshot = null
        repository.setOperatingMode(mode)
    }

    fun connectToDevice(device: BluetoothDevice) {
        lastPersistedSnapshot = null
        repository.connectToDevice(device)
    }

    fun connectToWifiHost(host: String, port: Int = BluetoothSppRepository.WIFI_TCP_PORT) {
        lastPersistedSnapshot = null
        repository.connectToWifiHost(host, port)
    }

    fun startVehicleNodeServer() {
        lastPersistedSnapshot = null
        repository.startVehicleNodeServer()
    }

    fun startWifiVehicleNodeServer() {
        lastPersistedSnapshot = null
        repository.startWifiVehicleNodeServer()
    }

    fun getLocalIpv4Address(): String? = repository.getLocalIpv4Address()

    fun disconnect() {
        lastPersistedSnapshot = null
        repository.disconnect()
    }

    fun setMotorsEnabled(enabled: Boolean) {
        repository.setMotorsEnabled(enabled)
    }

    fun setHoldToMove(enabled: Boolean) {
        repository.setHoldToMove(enabled)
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
        _uiMessage.value = "PARADA DE EMERGENCIA enviada ('S' • Motores detenidos)"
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

    @Synchronized
    private fun persistTelemetryIfNeeded(state: VehicleLiveState, isCritical: Boolean) {
        if (state.operatingMode != OperatingMode.CONSOLE_OPERATOR) return

        val snapshot = PersistedSnapshot(
            distanciaCm = state.distanciaCm,
            velocidadPwm = state.velocidadPwm,
            estadoMotor = state.estadoMotor,
            modoConduccion = state.modoConduccion,
            alertaOt = state.alertaOt,
            failSafeActivado = state.failSafeActivado
        )

        // Evita llenar el historial con lecturas repetidas cuando el vehículo no cambió de estado
        val previous = lastPersistedSnapshot
        if (snapshot == previous) return

        val now = System.currentTimeMillis()
        val hasSignificantChange = isCritical ||
            previous == null ||
            snapshot.estadoMotor != previous.estadoMotor ||
            snapshot.velocidadPwm != previous.velocidadPwm ||
            snapshot.modoConduccion != previous.modoConduccion ||
            snapshot.failSafeActivado != previous.failSafeActivado ||
            snapshot.alertaOt != previous.alertaOt

        // Si solo cambió la distancia (ej. al arrastrar el slider), limita el guardado a cada 1.5 s
        if (!hasSignificantChange && (now - lastFirestoreWriteMs) < DISTANCE_THROTTLE_MS) {
            return
        }

        val uid = Firebase.auth.currentUser?.uid ?: sessionManager.getUid().orEmpty()
        if (uid.isBlank()) return

        lastPersistedSnapshot = snapshot
        lastFirestoreWriteMs = now

        val safeDistancia = state.distanciaCm.coerceIn(0, 500)
        val safePwm = state.velocidadPwm.coerceIn(0, 255)
        val safeEstadoMotor = state.estadoMotor.take(50).ifBlank { "DETENIDO" }
        val safeModo = if (state.modoConduccion == Telemetria.MODO_MANUAL) {
            Telemetria.MODO_MANUAL
        } else {
            Telemetria.MODO_ASISTIDO
        }
        val safeAlerta = state.alertaOt.take(200).ifBlank { Telemetria.ALERTA_OK }

        val record = Telemetria(
            timestamp = Timestamp.now(),
            operadorUid = uid,
            distanciaCm = safeDistancia,
            velocidadPwm = safePwm,
            estadoMotor = safeEstadoMotor,
            modoConduccion = safeModo,
            alertaOt = safeAlerta,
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
        private const val DISTANCE_THROTTLE_MS = 1500L
    }
}
