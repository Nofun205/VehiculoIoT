package cl.inacap.vehiculoiot.ui

import android.app.Application
import android.bluetooth.BluetoothDevice
import android.util.Log
import androidx.lifecycle.AndroidViewModel
import cl.inacap.vehiculoiot.bluetooth.BluetoothSppRepository
import cl.inacap.vehiculoiot.bluetooth.OperatingMode
import cl.inacap.vehiculoiot.bluetooth.VehicleLiveState
import cl.inacap.vehiculoiot.model.Telemetria
import cl.inacap.vehiculoiot.power.AndroidPowerMetrics
import cl.inacap.vehiculoiot.power.PowerOptimizationManager
import cl.inacap.vehiculoiot.security.SecureSessionManager
import com.google.firebase.Firebase
import com.google.firebase.Timestamp
import com.google.firebase.auth.auth
import com.google.firebase.firestore.DocumentSnapshot
import com.google.firebase.firestore.FirebaseFirestoreException
import com.google.firebase.firestore.ListenerRegistration
import com.google.firebase.firestore.Query
import com.google.firebase.firestore.firestore
import com.google.firebase.firestore.firestoreSettings
import com.google.firebase.firestore.persistentCacheSettings
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * ViewModel compartido entre MainActivity, MonitorFragment y ActuatorFragment.
 * Mantiene vivo el socket Bluetooth SPP / Wi-Fi TCP al cambiar entre pestañas,
 * aplica optimización activa de energía en Android/MCU y gestiona la telemetría en Firestore.
 */
class VehicleSharedViewModel(application: Application) : AndroidViewModel(application) {

    private val repository = BluetoothSppRepository(application)
    private val sessionManager = SecureSessionManager(application)
    private val powerManager = PowerOptimizationManager(application)
    private val firestore = Firebase.firestore

    val liveState: StateFlow<VehicleLiveState> = repository.state

    private var manualEcoRequested: Boolean = false
    private val _powerMetrics = MutableStateFlow(powerManager.sampleMetrics(manualEcoRequested = false))
    val powerMetrics: StateFlow<AndroidPowerMetrics> = _powerMetrics.asStateFlow()

    private val _telemetryHistory = MutableStateFlow<List<Telemetria>>(emptyList())
    val telemetryHistory: StateFlow<List<Telemetria>> = _telemetryHistory.asStateFlow()

    private val _uiMessage = MutableStateFlow<String?>(null)
    val uiMessage: StateFlow<String?> = _uiMessage.asStateFlow()

    private val _firestoreError = MutableStateFlow<String?>(null)
    val firestoreError: StateFlow<String?> = _firestoreError.asStateFlow()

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
        configureFirestoreOfflineCache()
        applyCurrentPowerProfile(_powerMetrics.value)
        repository.onTelemetryUpdate = { state, isCritical ->
            persistTelemetryIfNeeded(state, isCritical)
        }
        startFirestoreHistoryListener()
    }

    private fun configureFirestoreOfflineCache() {
        runCatching {
            firestore.firestoreSettings = firestoreSettings {
                setLocalCacheSettings(persistentCacheSettings {})
            }
        }
    }

    fun refreshPowerMetrics() {
        val sampled = powerManager.sampleMetrics(manualEcoRequested = manualEcoRequested)
        _powerMetrics.value = sampled
        applyCurrentPowerProfile(sampled)
    }

    fun setManualEcoMode(enabled: Boolean) {
        if (manualEcoRequested == enabled) return
        manualEcoRequested = enabled
        val sampled = powerManager.sampleMetrics(manualEcoRequested = enabled)
        _powerMetrics.value = sampled
        applyCurrentPowerProfile(sampled)
        _uiMessage.value = if (sampled.ecoModeActive) {
            "Modo Eco activo: HB ${sampled.heartbeatIntervalMs} ms, Firestore cada ${sampled.firestoreThrottleMs / 1000}s y ahorro MCU."
        } else {
            "Modo Normal activo: HB ${sampled.heartbeatIntervalMs} ms y telemetría estándar."
        }
    }

    private fun applyCurrentPowerProfile(metrics: AndroidPowerMetrics) {
        repository.updatePowerProfile(
            ecoModeActive = metrics.ecoModeActive,
            heartbeatIntervalMs = metrics.heartbeatIntervalMs,
            maxReconnectAttempts = metrics.maxReconnectAttempts,
        )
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
        _uiMessage.value = "PARADA DE EMERGENCIA enviada (EMG • AES-128-CBC)"
    }

    fun resetFailSafeSession() {
        repository.resetFailSafeSession()
        _uiMessage.value = "Solicitud de reinicio Fail-Safe enviada."
    }

    fun togglePauseHeartbeatForTest(): Boolean {
        val paused = repository.togglePauseHeartbeatForTest()
        val hbMs = _powerMetrics.value.heartbeatIntervalMs
        _uiMessage.value = if (paused) {
            "Heartbeat pausado (prueba Fail-Safe >1000 ms)…"
        } else {
            "Heartbeat reanudado ($hbMs ms)."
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

        // En Modo Eco aumenta el intervalo de guardado en Firestore (5 s vs 1.5 s) para ahorrar radio/batería
        val throttleMs = _powerMetrics.value.firestoreThrottleMs
        if (!hasSignificantChange && (now - lastFirestoreWriteMs) < throttleMs) {
            return
        }

        val uid = Firebase.auth.currentUser?.uid.orEmpty()
        if (uid.isBlank()) {
            val msg = "Sin sesión activa en Firebase Auth para guardar telemetría."
            Log.w(TAG, msg)
            _firestoreError.value = msg
            return
        }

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

        firestore.collection(Telemetria.COLLECTION)
            .add(record.toFirestoreMap())
            .addOnSuccessListener { docRef ->
                Log.d(TAG, "Telemetría guardada en Firestore: ${docRef.id}")
                if (_firestoreError.value?.startsWith("Error al guardar") == true) {
                    _firestoreError.value = null
                }
            }
            .addOnFailureListener { error ->
                synchronized(this) {
                    if (lastPersistedSnapshot == snapshot) {
                        lastPersistedSnapshot = null
                    }
                }
                val detail = formatFirestoreError("Error al guardar telemetría", error)
                Log.e(TAG, detail, error)
                _firestoreError.value = detail
            }
    }

    fun refreshFirestoreHistory() {
        _firestoreError.value = null
        startFirestoreHistoryListener()
    }

    private fun startFirestoreHistoryListener() {
        historyListener?.remove()
        val currentUser = Firebase.auth.currentUser
        if (currentUser == null) {
            _firestoreError.value = "Sin sesión activa en Firebase Auth. Cierra sesión y vuelve a ingresar."
            return
        }

        historyListener = firestore.collection(Telemetria.COLLECTION)
            .orderBy(Telemetria.FIELD_TIMESTAMP, Query.Direction.DESCENDING)
            .limit(20)
            .addSnapshotListener { snapshots, error ->
                if (error != null) {
                    val detail = formatFirestoreError("Error al leer historial", error)
                    Log.e(TAG, detail, error)
                    _firestoreError.value = detail
                    return@addSnapshotListener
                }
                if (snapshots == null) return@addSnapshotListener

                _firestoreError.value = null
                val items = snapshots.documents.mapNotNull { doc ->
                    parseTelemetriaSafely(doc)
                }
                _telemetryHistory.value = items
            }
    }

    private fun parseTelemetriaSafely(doc: DocumentSnapshot): Telemetria? {
        return runCatching {
            doc.toObject(Telemetria::class.java)?.copy(id = doc.id)
        }.getOrElse { error ->
            Log.w(TAG, "Documento ${doc.id} con formato no estándar; usando lectura segura", error)
            runCatching {
                Telemetria(
                    id = doc.id,
                    timestamp = doc.getTimestamp(Telemetria.FIELD_TIMESTAMP) ?: Timestamp.now(),
                    operadorUid = doc.getString(Telemetria.FIELD_OPERADOR_UID).orEmpty(),
                    distanciaCm = (doc.getLong(Telemetria.FIELD_DISTANCIA_CM) ?: 0L).toInt(),
                    velocidadPwm = (doc.getLong(Telemetria.FIELD_VELOCIDAD_PWM) ?: 0L).toInt(),
                    estadoMotor = doc.getString(Telemetria.FIELD_ESTADO_MOTOR).orEmpty().ifBlank { "DETENIDO" },
                    modoConduccion = doc.getString(Telemetria.FIELD_MODO_CONDUCCION).orEmpty()
                        .ifBlank { Telemetria.MODO_ASISTIDO },
                    alertaOt = doc.getString(Telemetria.FIELD_ALERTA_OT).orEmpty()
                        .ifBlank { Telemetria.ALERTA_OK },
                    failSafeActivado = doc.getBoolean(Telemetria.FIELD_FAIL_SAFE) ?: false
                )
            }.getOrNull()
        }
    }

    private fun formatFirestoreError(prefix: String, error: Exception): String {
        val code = (error as? FirebaseFirestoreException)?.code
        return when (code) {
            FirebaseFirestoreException.Code.PERMISSION_DENIED ->
                "$prefix (PERMISSION_DENIED): Revisa las reglas de Firestore y que tu usuario tenga validado=true y rol='operador'/'admin'."
            FirebaseFirestoreException.Code.UNAVAILABLE ->
                "$prefix (UNAVAILABLE): Sin conexión con Cloud Firestore. Verifica Internet en el dispositivo."
            FirebaseFirestoreException.Code.NOT_FOUND ->
                "$prefix (NOT_FOUND): La base de datos Cloud Firestore no existe o no está habilitada en el proyecto."
            FirebaseFirestoreException.Code.FAILED_PRECONDITION ->
                "$prefix (FAILED_PRECONDITION): Falta índice o configuración en Firestore (${error.localizedMessage ?: "error"})."
            else -> "$prefix: ${error.localizedMessage ?: error.javaClass.simpleName}"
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
    }

    companion object {
        private const val TAG = "VehiculoIoT_Firestore"
    }
}
