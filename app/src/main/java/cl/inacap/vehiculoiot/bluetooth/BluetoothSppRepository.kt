package cl.inacap.vehiculoiot.bluetooth

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothServerSocket
import android.bluetooth.BluetoothSocket
import android.content.Context
import cl.inacap.vehiculoiot.model.Telemetria
import cl.inacap.vehiculoiot.power.PowerOptimizationPolicy
import cl.inacap.vehiculoiot.security.Aes128FrameCipher
import cl.inacap.vehiculoiot.security.FrameDecodeResult
import cl.inacap.vehiculoiot.security.MutualAuthHandshake
import cl.inacap.vehiculoiot.security.ProtocolFrame
import cl.inacap.vehiculoiot.security.SecureSessionManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.BufferedReader
import java.io.IOException
import java.io.InputStream
import java.io.InputStreamReader
import java.io.OutputStream
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

enum class OperatingMode {
    CONSOLE_OPERATOR,
    VEHICLE_NODE_SIMULATOR,
}

enum class ConnectionStatus {
    DISCONNECTED,
    LISTENING,
    CONNECTING,
    RECONNECTING,
    CONNECTED,
    ERROR,
}

enum class LinkProtocol {
    SECURE_AES128,
}

enum class MutualAuthStatus {
    NONE,
    IN_PROGRESS,
    VERIFIED,
    FAILED,
}

data class VehicleLiveState(
    val operatingMode: OperatingMode = OperatingMode.CONSOLE_OPERATOR,
    val linkProtocol: LinkProtocol = LinkProtocol.SECURE_AES128,
    val connectionStatus: ConnectionStatus = ConnectionStatus.DISCONNECTED,
    val mutualAuthStatus: MutualAuthStatus = MutualAuthStatus.NONE,
    val connectedDeviceName: String = "Sin conexión",
    val transportLabel: String = "Sin enlace",
    val statusDetail: String = "Desconectado",
    val reconnectAttempt: Int = 0,
    val maxReconnectAttempts: Int = PowerOptimizationPolicy.NORMAL_MAX_RECONNECT_ATTEMPTS,
    val distanciaCm: Int = 50,
    val hasLiveSensorReading: Boolean = false,
    val velocidadPwm: Int = 0,
    val pwmSliderPercent: Int = 60,
    val estadoMotor: String = "DETENIDO",
    val modoConduccion: String = Telemetria.MODO_ASISTIDO,
    val motoresHabilitados: Boolean = false,
    val holdToMove: Boolean = false,
    val failSafeActivado: Boolean = false,
    val alertaOt: String = Telemetria.ALERTA_OK,
    val heartbeatActive: Boolean = false,
    val heartbeatPulseToggle: Boolean = false,
    val lastTxSeq: Long = 0,
    val lastRxSeq: Long = 0,
    val lastFrameLog: String = "Sin comandos aún",
    // Telemetría energética y de buffer offline reportada por el microcontrolador Arduino
    val hasMcuPowerTelemetry: Boolean = false,
    val mcuVccMv: Int = 0,
    val mcuCurrentMa: Int = 0,
    val mcuPowerMw: Int = 0,
    val mcuEcoActive: Boolean = false,
    val mcuBufferPending: Int = 0,
    val mcuBufferSyncedTotal: Int = 0,
)

/**
 * Repositorio unificado Bluetooth Clásico SPP (UUID 00001101-0000-1000-8000-00805F9B34FB)
 * y Wi-Fi TCP con seguridad extremo a extremo (ISO/IEC 27400):
 * - Cifrado AES-128-CBC con IV aleatorio + Base64 en TODOS los enlaces (incluyendo HC-05).
 * - Verificación de integridad CRC-16/CCITT-FALSE y secuencia anti-replay (SEQ).
 * - Autenticación mutua Challenge-Response en 3 pasos antes de aceptar comandos de movimiento.
 * - Heartbeat periódico (400 ms normal / 600 ms Eco) + Watchdog Fail-Safe (>1000 ms).
 * - Reconexión automática con backoff exponencial ante caídas inesperadas (BT SPP y Wi-Fi TCP).
 */
class BluetoothSppRepository(context: Context) {

    private sealed interface ReconnectTarget {
        data class BluetoothClient(val device: BluetoothDevice) : ReconnectTarget
        data class WifiClient(val host: String, val port: Int) : ReconnectTarget
        data object BluetoothServer : ReconnectTarget
        data class WifiServer(val port: Int) : ReconnectTarget
    }

    private val appContext = context.applicationContext
    private val bluetoothManager = appContext.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
    private val bluetoothAdapter: BluetoothAdapter? = bluetoothManager?.adapter
    private val sessionManager = SecureSessionManager(appContext)
    private val frameCipher = Aes128FrameCipher(sessionManager.getOrInitAes128Key())

    private val repoScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val writeMutex = Mutex()
    private val linkLossHandling = AtomicBoolean(false)

    private val _state = MutableStateFlow(VehicleLiveState())
    val state: StateFlow<VehicleLiveState> = _state.asStateFlow()

    @Volatile
    private var activeSocket: BluetoothSocket? = null

    @Volatile
    private var serverSocket: BluetoothServerSocket? = null

    @Volatile
    private var activeTcpSocket: Socket? = null

    @Volatile
    private var tcpServerSocket: ServerSocket? = null

    @Volatile
    private var outputStream: OutputStream? = null

    private var connectionJob: Job? = null
    private var readerJob: Job? = null
    private var heartbeatJob: Job? = null
    private var vehicleWatchdogJob: Job? = null
    private var authTimeoutJob: Job? = null
    private var reconnectJob: Job? = null

    private val txSeqCounter = AtomicLong(0L)

    @Volatile
    private var lastRxSeq: Long = 0L

    @Volatile
    private var lastRxTimestampMs: Long = 0L

    @Volatile
    private var pauseHeartbeatForTest: Boolean = false

    @Volatile
    private var pendingClientNonce: String? = null

    @Volatile
    private var pendingServerNonce: String? = null

    @Volatile
    private var isManualDisconnect: Boolean = true

    @Volatile
    private var lastReconnectTarget: ReconnectTarget? = null

    @Volatile
    private var currentEcoModeActive: Boolean = false

    @Volatile
    private var currentHeartbeatIntervalMs: Long = PowerOptimizationPolicy.NORMAL_HEARTBEAT_MS

    @Volatile
    private var currentMaxReconnectAttempts: Int = PowerOptimizationPolicy.NORMAL_MAX_RECONNECT_ATTEMPTS

    var onTelemetryUpdate: ((VehicleLiveState, Boolean) -> Unit)? = null

    fun isBluetoothSupported(): Boolean = bluetoothAdapter != null

    fun isBluetoothEnabled(): Boolean = bluetoothAdapter?.isEnabled == true

    @SuppressLint("MissingPermission")
    fun getPairedDevices(): List<BluetoothDevice> {
        return try {
            bluetoothAdapter?.bondedDevices?.sortedBy { it.name ?: it.address }.orEmpty()
        } catch (_: SecurityException) {
            emptyList()
        }
    }

    /**
     * Aplica el perfil activo de optimización de energía en Android y lo sincroniza con el vehículo.
     */
    fun updatePowerProfile(
        ecoModeActive: Boolean,
        heartbeatIntervalMs: Long,
        maxReconnectAttempts: Int,
    ) {
        val changedEco = currentEcoModeActive != ecoModeActive
        currentEcoModeActive = ecoModeActive
        currentHeartbeatIntervalMs = heartbeatIntervalMs
        currentMaxReconnectAttempts = maxReconnectAttempts

        _state.update { it.copy(maxReconnectAttempts = maxReconnectAttempts) }

        val current = _state.value
        val canSendPowerCmd = changedEco &&
            (current.connectionStatus == ConnectionStatus.CONNECTED) &&
            (current.mutualAuthStatus == MutualAuthStatus.VERIFIED) &&
            (current.operatingMode == OperatingMode.CONSOLE_OPERATOR)
        if (canSendPowerCmd) {
            repoScope.launch {
                sendEncryptedFrame(
                    ProtocolFrame.CMD_POWER_MODE,
                    if (ecoModeActive) "1" else "0",
                )
            }
        }
    }

    fun setOperatingMode(mode: OperatingMode) {
        if (_state.value.operatingMode == mode) return
        disconnect()
        _state.update {
            it.copy(
                operatingMode = mode,
                linkProtocol = LinkProtocol.SECURE_AES128,
                connectionStatus = ConnectionStatus.DISCONNECTED,
                mutualAuthStatus = MutualAuthStatus.NONE,
                connectedDeviceName = "Sin conexión",
                transportLabel = "Sin enlace",
                statusDetail = if (mode == OperatingMode.CONSOLE_OPERATOR) {
                    "Modo Consola listo (AES-128-CBC + Autenticación Mutua)"
                } else {
                    "Modo Nodo Vehículo listo para escuchar (AES-128-CBC)"
                },
                hasLiveSensorReading = mode == OperatingMode.VEHICLE_NODE_SIMULATOR,
                velocidadPwm = 0,
                estadoMotor = "DETENIDO",
                failSafeActivado = false,
                alertaOt = Telemetria.ALERTA_OK,
                heartbeatActive = false,
                reconnectAttempt = 0,
            )
        }
    }

    /**
     * Modo Consola Operador: conecta como cliente Bluetooth SPP a Arduino HC-05 o 2do Android
     * usando AES-128-CBC + CRC-16 + anti-replay + autenticación mutua Challenge-Response.
     */
    @SuppressLint("MissingPermission")
    fun connectToDevice(device: BluetoothDevice) {
        disconnectInternal(manual = false)
        isManualDisconnect = false
        lastReconnectTarget = ReconnectTarget.BluetoothClient(device)
        openBluetoothClientConnection(device)
    }

    @SuppressLint("MissingPermission")
    private fun openBluetoothClientConnection(device: BluetoothDevice) {
        val peerName = safeDeviceLabel(device)
        _state.update {
            it.copy(
                operatingMode = OperatingMode.CONSOLE_OPERATOR,
                linkProtocol = LinkProtocol.SECURE_AES128,
                connectionStatus = ConnectionStatus.CONNECTING,
                mutualAuthStatus = MutualAuthStatus.NONE,
                connectedDeviceName = peerName,
                transportLabel = "Bluetooth SPP",
                statusDetail = "Conectando vía Bluetooth SPP cifrado a $peerName…",
                hasLiveSensorReading = false,
                failSafeActivado = false,
                alertaOt = Telemetria.ALERTA_OK,
            )
        }

        connectionJob?.cancel()
        connectionJob = repoScope.launch {
            try {
                try {
                    bluetoothAdapter?.cancelDiscovery()
                } catch (_: SecurityException) {
                    // Ignorar si no tiene permiso SCAN en dispositivo antiguo
                }

                val socket = connectRfcommWithFallback(device)
                activeSocket = socket
                onStreamsEstablished(
                    input = socket.inputStream,
                    output = socket.outputStream,
                    peerName = peerName,
                    transportLabel = "Bluetooth SPP",
                    isServer = false,
                    preserveFailSafe = false,
                )
            } catch (e: Exception) {
                closeStreamsQuietly()
                _state.update {
                    it.copy(
                        connectionStatus = ConnectionStatus.ERROR,
                        mutualAuthStatus = MutualAuthStatus.NONE,
                        statusDetail = "Error BT SPP: ${e.localizedMessage ?: "sin respuesta SPP"}",
                        heartbeatActive = false,
                    )
                }
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun connectRfcommWithFallback(device: BluetoothDevice): BluetoothSocket {
        return try {
            val secureSocket = device.createRfcommSocketToServiceRecord(SPP_UUID)
            secureSocket.connect()
            secureSocket
        } catch (primaryError: IOException) {
            try {
                val insecureSocket = device.createInsecureRfcommSocketToServiceRecord(SPP_UUID)
                insecureSocket.connect()
                insecureSocket
            } catch (_: IOException) {
                throw primaryError
            }
        }
    }

    /**
     * Modo Consola Operador (Cliente Wi-Fi TCP): conecta por red local al Nodo Vehículo
     * con AES-128-CBC + CRC-16 + anti-replay + autenticación mutua + reconexión automática.
     */
    fun connectToWifiHost(host: String, port: Int = WIFI_TCP_PORT) {
        val cleanHost = host.trim()
        if (cleanHost.isEmpty()) return
        disconnectInternal(manual = false)
        isManualDisconnect = false
        lastReconnectTarget = ReconnectTarget.WifiClient(cleanHost, port)
        openWifiClientConnection(cleanHost, port)
    }

    private fun openWifiClientConnection(cleanHost: String, port: Int) {
        _state.update {
            it.copy(
                operatingMode = OperatingMode.CONSOLE_OPERATOR,
                linkProtocol = LinkProtocol.SECURE_AES128,
                connectionStatus = ConnectionStatus.CONNECTING,
                mutualAuthStatus = MutualAuthStatus.NONE,
                connectedDeviceName = "$cleanHost:$port",
                transportLabel = "Wi-Fi TCP",
                statusDetail = "Conectando vía Wi-Fi TCP cifrado a $cleanHost:$port…",
                failSafeActivado = false,
                alertaOt = Telemetria.ALERTA_OK,
            )
        }

        connectionJob?.cancel()
        connectionJob = repoScope.launch(Dispatchers.IO) {
            try {
                val socket = Socket()
                socket.tcpNoDelay = true
                socket.connect(InetSocketAddress(cleanHost, port), 5000)
                activeTcpSocket = socket
                onStreamsEstablished(
                    input = socket.getInputStream(),
                    output = socket.getOutputStream(),
                    peerName = "$cleanHost:$port",
                    transportLabel = "Wi-Fi TCP",
                    isServer = false,
                    preserveFailSafe = false,
                )
            } catch (e: Exception) {
                closeStreamsQuietly()
                _state.update {
                    it.copy(
                        connectionStatus = ConnectionStatus.ERROR,
                        mutualAuthStatus = MutualAuthStatus.NONE,
                        statusDetail = "Error Wi-Fi TCP: ${e.localizedMessage ?: "no se pudo conectar"}",
                        heartbeatActive = false,
                    )
                }
            }
        }
    }

    /**
     * Modo Nodo Vehículo (Servidor SPP): escucha conexiones entrantes en un 2do Android.
     */
    @SuppressLint("MissingPermission")
    fun startVehicleNodeServer() {
        disconnectInternal(manual = false)
        isManualDisconnect = false
        lastReconnectTarget = ReconnectTarget.BluetoothServer
        openBluetoothServerListener(preserveFailSafe = false)
    }

    @SuppressLint("MissingPermission")
    private fun openBluetoothServerListener(preserveFailSafe: Boolean) {
        _state.update {
            it.copy(
                operatingMode = OperatingMode.VEHICLE_NODE_SIMULATOR,
                linkProtocol = LinkProtocol.SECURE_AES128,
                connectionStatus = ConnectionStatus.LISTENING,
                mutualAuthStatus = MutualAuthStatus.NONE,
                connectedDeviceName = "Esperando Consola…",
                transportLabel = "Bluetooth SPP",
                statusDetail = "Servidor SPP escuchando (AES-128 + Auth Mutua)…",
                hasLiveSensorReading = true,
                velocidadPwm = 0,
                estadoMotor = if (preserveFailSafe) "FAIL-SAFE DETENIDO" else "DETENIDO",
                failSafeActivado = if (preserveFailSafe) it.failSafeActivado else false,
                alertaOt = if (preserveFailSafe) it.alertaOt else Telemetria.ALERTA_OK,
                heartbeatActive = false,
            )
        }

        connectionJob?.cancel()
        connectionJob = repoScope.launch {
            try {
                val adapter = bluetoothAdapter
                    ?: throw IOException("Adaptador Bluetooth no disponible.")
                val srv = adapter.listenUsingRfcommWithServiceRecord(SERVICE_NAME, SPP_UUID)
                serverSocket = srv

                val clientSocket = srv.accept()
                try {
                    srv.close()
                } catch (_: IOException) {
                }
                serverSocket = null
                activeSocket = clientSocket

                val remoteName = try {
                    clientSocket.remoteDevice?.name ?: clientSocket.remoteDevice?.address ?: "Consola Operador"
                } catch (_: SecurityException) {
                    "Consola Operador"
                }
                onStreamsEstablished(
                    input = clientSocket.inputStream,
                    output = clientSocket.outputStream,
                    peerName = remoteName,
                    transportLabel = "Bluetooth SPP",
                    isServer = true,
                    preserveFailSafe = preserveFailSafe,
                )
            } catch (e: Exception) {
                if (isActive && !isManualDisconnect) {
                    closeStreamsQuietly()
                    _state.update {
                        it.copy(
                            connectionStatus = ConnectionStatus.ERROR,
                            mutualAuthStatus = MutualAuthStatus.NONE,
                            statusDetail = "Servidor SPP detenido: ${e.localizedMessage ?: "error"}",
                            heartbeatActive = false,
                        )
                    }
                }
            }
        }
    }

    /**
     * Modo Nodo Vehículo (Servidor Wi-Fi TCP): escucha en el puerto 8888 en la red Wi-Fi local.
     */
    fun startWifiVehicleNodeServer(port: Int = WIFI_TCP_PORT) {
        disconnectInternal(manual = false)
        isManualDisconnect = false
        lastReconnectTarget = ReconnectTarget.WifiServer(port)
        openWifiServerListener(port, preserveFailSafe = false)
    }

    private fun openWifiServerListener(port: Int, preserveFailSafe: Boolean) {
        val localIp = getLocalIpv4Address() ?: "IP Wi-Fi no detectada"
        _state.update {
            it.copy(
                operatingMode = OperatingMode.VEHICLE_NODE_SIMULATOR,
                linkProtocol = LinkProtocol.SECURE_AES128,
                connectionStatus = ConnectionStatus.LISTENING,
                mutualAuthStatus = MutualAuthStatus.NONE,
                connectedDeviceName = "$localIp:$port",
                transportLabel = "Wi-Fi TCP",
                statusDetail = "Servidor Wi-Fi TCP en $localIp:$port (AES-128 + Auth Mutua)…",
                hasLiveSensorReading = true,
                velocidadPwm = 0,
                estadoMotor = if (preserveFailSafe) "FAIL-SAFE DETENIDO" else "DETENIDO",
                failSafeActivado = if (preserveFailSafe) it.failSafeActivado else false,
                alertaOt = if (preserveFailSafe) it.alertaOt else Telemetria.ALERTA_OK,
                heartbeatActive = false,
            )
        }

        connectionJob?.cancel()
        connectionJob = repoScope.launch {
            try {
                val srv = ServerSocket().apply {
                    reuseAddress = true
                    bind(InetSocketAddress(port))
                }
                tcpServerSocket = srv

                val clientSocket = srv.accept()
                clientSocket.tcpNoDelay = true
                try {
                    srv.close()
                } catch (_: IOException) {
                }
                tcpServerSocket = null
                activeTcpSocket = clientSocket

                val remoteIp = clientSocket.inetAddress?.hostAddress ?: "Consola Wi-Fi"
                onStreamsEstablished(
                    input = clientSocket.getInputStream(),
                    output = clientSocket.getOutputStream(),
                    peerName = remoteIp,
                    transportLabel = "Wi-Fi TCP",
                    isServer = true,
                    preserveFailSafe = preserveFailSafe,
                )
            } catch (e: Exception) {
                if (isActive && !isManualDisconnect) {
                    closeStreamsQuietly()
                    _state.update {
                        it.copy(
                            connectionStatus = ConnectionStatus.ERROR,
                            mutualAuthStatus = MutualAuthStatus.NONE,
                            statusDetail = "Servidor Wi-Fi TCP detenido: ${e.localizedMessage ?: "error"}",
                            heartbeatActive = false,
                        )
                    }
                }
            }
        }
    }

    fun getLocalIpv4Address(): String? {
        return try {
            val interfaces = NetworkInterface.getNetworkInterfaces()?.toList().orEmpty()
            val candidates = mutableListOf<Pair<String, String>>()
            for (ni in interfaces) {
                if (!ni.isUp || ni.isLoopback) continue
                for (addr in ni.inetAddresses.toList()) {
                    if (addr is Inet4Address && !addr.isLoopbackAddress) {
                        val host = addr.hostAddress ?: continue
                        candidates.add(ni.name to host)
                    }
                }
            }
            candidates.firstOrNull { (name, _) -> name.startsWith("wlan") }?.second
                ?: candidates.firstOrNull()?.second
        } catch (_: Exception) {
            null
        }
    }

    private fun onStreamsEstablished(
        input: InputStream,
        output: OutputStream,
        peerName: String,
        transportLabel: String,
        isServer: Boolean,
        preserveFailSafe: Boolean,
    ) {
        linkLossHandling.set(false)
        reconnectJob?.cancel()
        outputStream = output
        txSeqCounter.set(0L)
        lastRxSeq = 0L
        lastRxTimestampMs = System.currentTimeMillis()
        pauseHeartbeatForTest = false
        pendingClientNonce = null
        pendingServerNonce = null

        _state.update {
            it.copy(
                linkProtocol = LinkProtocol.SECURE_AES128,
                connectionStatus = ConnectionStatus.CONNECTED,
                mutualAuthStatus = MutualAuthStatus.IN_PROGRESS,
                connectedDeviceName = peerName,
                transportLabel = transportLabel,
                statusDetail = "Autenticación mutua AES-128 en curso ($transportLabel)…",
                reconnectAttempt = 0,
                hasLiveSensorReading = isServer,
                motoresHabilitados = false,
                velocidadPwm = 0,
                estadoMotor = if (preserveFailSafe) "FAIL-SAFE DETENIDO" else "DETENIDO",
                failSafeActivado = preserveFailSafe && it.failSafeActivado,
                alertaOt = if (preserveFailSafe && it.failSafeActivado) {
                    "Reconectado automáticamente • Reinicia sesión Fail-Safe para operar."
                } else {
                    Telemetria.ALERTA_OK
                },
                heartbeatActive = false,
                lastTxSeq = 0,
                lastRxSeq = 0,
                lastFrameLog = "Iniciando Challenge-Response AES-128 ($transportLabel)…",
            )
        }

        startReaderLoop(input, isServer)
        startMutualAuthTimeout(isServer)

        if (!isServer) {
            startClientMutualAuthHandshake()
        }
    }

    /**
     * Consola Operador: envía reto cifrado AUTH C:<nonce> (con 1 reintento por latencia HC-05).
     */
    private fun startClientMutualAuthHandshake() {
        val clientNonce = MutualAuthHandshake.generateNonceHex()
        pendingClientNonce = clientNonce
        repoScope.launch {
            // Pequeña espera para estabilizar el buffer del HC-05 tras abrir RFCOMM
            delay(250.milliseconds)
            if (_state.value.connectionStatus != ConnectionStatus.CONNECTED ||
                _state.value.mutualAuthStatus != MutualAuthStatus.IN_PROGRESS
            ) {
                return@launch
            }
            val payload = MutualAuthHandshake.buildClientHello(clientNonce)
            sendEncryptedFrame(ProtocolFrame.CMD_AUTH, payload)

            // Reintento único si el módulo HC-05 descartó bytes iniciales al enlazar
            delay(1800.milliseconds)
            if (_state.value.connectionStatus == ConnectionStatus.CONNECTED &&
                _state.value.mutualAuthStatus == MutualAuthStatus.IN_PROGRESS &&
                pendingClientNonce == clientNonce
            ) {
                sendEncryptedFrame(ProtocolFrame.CMD_AUTH, payload)
            }
        }
    }

    private fun startMutualAuthTimeout(isServer: Boolean) {
        authTimeoutJob?.cancel()
        authTimeoutJob = repoScope.launch {
            delay(AUTH_TIMEOUT_MS.milliseconds)
            val current = _state.value
            if (current.connectionStatus == ConnectionStatus.CONNECTED &&
                current.mutualAuthStatus != MutualAuthStatus.VERIFIED
            ) {
                failMutualAuth(
                    reason = "Tiempo agotado esperando autenticación mutua AES-128 (verifica clave/firmware).",
                    isServer = isServer,
                )
            }
        }
    }

    private fun failMutualAuth(reason: String, isServer: Boolean) {
        authTimeoutJob?.cancel()
        _state.update {
            it.copy(
                mutualAuthStatus = MutualAuthStatus.FAILED,
                alertaOt = "ALERTA SEGURIDAD: $reason",
                statusDetail = "Autenticación mutua rechazada",
                lastFrameLog = "AUTH MUTUA FALLIDA",
                motoresHabilitados = false,
                velocidadPwm = 0,
            )
        }
        if (!isServer) {
            onTelemetryUpdate?.invoke(_state.value, true)
        }
        handleUnexpectedLinkLoss(isServer)
    }

    private fun startReaderLoop(inputStream: InputStream, isServer: Boolean) {
        readerJob?.cancel()
        readerJob = repoScope.launch {
            try {
                val reader = BufferedReader(InputStreamReader(inputStream, Charsets.UTF_8))
                while (isActive) {
                    val line = reader.readLine() ?: break
                    if (line.isBlank()) continue

                    when (val decoded = frameCipher.decryptAndValidate(line, lastRxSeq)) {
                        is FrameDecodeResult.Valid -> {
                            val frame = decoded.frame
                            lastRxSeq = frame.seq
                            lastRxTimestampMs = System.currentTimeMillis()
                            if (isServer) {
                                handleServerIncomingCommand(frame)
                            } else {
                                handleConsoleIncomingFrame(frame)
                            }
                        }

                        is FrameDecodeResult.ReplayDetected -> {
                            val alert = "ALERTA ISO 27400: Ataque Replay bloqueado (SEQ ${decoded.receivedSeq} <= ${decoded.lastAcceptedSeq})"
                            _state.update {
                                it.copy(
                                    alertaOt = alert,
                                    lastFrameLog = "REPLAY DESCARTADO SEQ=${decoded.receivedSeq}",
                                )
                            }
                            onTelemetryUpdate?.invoke(_state.value, true)
                        }

                        is FrameDecodeResult.InvalidCrc -> {
                            val alert = "ALERTA INTEGRIDAD: CRC-16 inválido (esp=${decoded.expected}, rec=${decoded.received})"
                            _state.update {
                                it.copy(
                                    alertaOt = alert,
                                    lastFrameLog = "CRC-16 INVÁLIDO",
                                )
                            }
                            onTelemetryUpdate?.invoke(_state.value, true)
                        }

                        is FrameDecodeResult.InvalidCrypto -> {
                            _state.update {
                                it.copy(
                                    alertaOt = "ALERTA AES-128: Trama corrupta o clave distinta",
                                    lastFrameLog = "ERROR AES-128",
                                )
                            }
                        }

                        is FrameDecodeResult.InvalidFormat -> {
                            _state.update {
                                it.copy(lastFrameLog = "Trama con formato inválido descartada")
                            }
                        }
                    }
                }
                handleUnexpectedLinkLoss(isServer)
            } catch (_: IOException) {
                if (isActive) {
                    handleUnexpectedLinkLoss(isServer)
                }
            }
        }
    }

    /**
     * Modo Consola: envía Heartbeat automático (400 ms normal / 600 ms Eco) y supervisa telemetría.
     */
    private fun startConsoleHeartbeatLoop() {
        heartbeatJob?.cancel()
        heartbeatJob = repoScope.launch {
            while (isActive && _state.value.connectionStatus == ConnectionStatus.CONNECTED) {
                if (!pauseHeartbeatForTest) {
                    val ok = sendEncryptedFrame(ProtocolFrame.CMD_HEARTBEAT, "0")
                    if (!ok) {
                        handleUnexpectedLinkLoss(isServer = false)
                        break
                    }
                    _state.update {
                        it.copy(
                            heartbeatActive = true,
                            heartbeatPulseToggle = !it.heartbeatPulseToggle,
                        )
                    }
                } else {
                    _state.update { it.copy(heartbeatActive = false) }
                }

                // Verificar si el nodo dejó de responder por más de 2.5 segundos
                val silentMs = System.currentTimeMillis() - lastRxTimestampMs
                if (silentMs > CONSOLE_RX_TIMEOUT_MS && !_state.value.failSafeActivado) {
                    _state.update {
                        it.copy(
                            velocidadPwm = 0,
                            estadoMotor = "SIN TELEMETRÍA",
                            alertaOt = "ADVERTENCIA OT: Sin telemetría del vehículo (${silentMs}ms)",
                        )
                    }
                }

                delay(currentHeartbeatIntervalMs.milliseconds)
            }
        }
    }

    /**
     * Modo Nodo Vehículo (2do Android): Watchdog Fail-Safe 1000 ms + envío periódico de telemetría.
     */
    private fun startVehicleNodeWatchdogAndTelemetryLoop() {
        vehicleWatchdogJob?.cancel()
        vehicleWatchdogJob = repoScope.launch {
            var tickCounter = 0
            while (isActive && _state.value.connectionStatus == ConnectionStatus.CONNECTED) {
                val now = System.currentTimeMillis()
                val elapsedSinceHeartbeat = now - lastRxTimestampMs

                // Watchdog Timeout de 1000 ms: corte automático Fail-Safe
                if (elapsedSinceHeartbeat > WATCHDOG_TIMEOUT_MS) {
                    val wasAlreadyFailSafe = _state.value.failSafeActivado
                    _state.update {
                        it.copy(
                            velocidadPwm = 0,
                            estadoMotor = "FAIL-SAFE DETENIDO",
                            motoresHabilitados = false,
                            failSafeActivado = true,
                            heartbeatActive = false,
                            alertaOt = "FAIL-SAFE ACTIVADO: Watchdog Timeout (>1000 ms). Requiere nueva sesión.",
                        )
                    }
                    if (!wasAlreadyFailSafe) {
                        sendCurrentVehicleTelemetry()
                    }
                } else {
                    // Interbloqueo OT en tiempo real si el obstáculo se acerca en reversa (<= 20 cm)
                    val current = _state.value
                    if (current.estadoMotor.startsWith("RETROCEDIENDO") &&
                        current.modoConduccion == Telemetria.MODO_ASISTIDO &&
                        current.distanciaCm <= OT_INTERLOCK_DISTANCE_CM
                    ) {
                        _state.update {
                            it.copy(
                                velocidadPwm = 0,
                                estadoMotor = "BLOQUEADO OT",
                                alertaOt = "INTERBLOQUEO OT: Obstáculo a ${current.distanciaCm} cm (≤ 20 cm). Reversa bloqueada.",
                            )
                        }
                        sendCurrentVehicleTelemetry()
                    }
                }

                // Enviar telemetría hacia la consola cada 400 ms (o 600 ms en modo Eco)
                tickCounter++
                val periodTicks = if (currentEcoModeActive) 3 else 2
                if (tickCounter % periodTicks == 0) {
                    sendCurrentVehicleTelemetry()
                }
                delay(200.milliseconds)
            }
        }
    }

    private fun handleServerIncomingCommand(frame: ProtocolFrame) {
        val current = _state.value
        val logText = "RX #${frame.seq} ${frame.cmd}=${frame.value}"

        // 1. Paso de Autenticación Mutua en el Nodo Vehículo (Servidor)
        if (frame.cmd == ProtocolFrame.CMD_AUTH) {
            val clientNonce = MutualAuthHandshake.parseClientHello(frame.value)
            if (clientNonce != null) {
                val vehicleNonce = MutualAuthHandshake.generateNonceHex()
                pendingServerNonce = vehicleNonce
                _state.update {
                    it.copy(
                        lastRxSeq = frame.seq,
                        mutualAuthStatus = MutualAuthStatus.IN_PROGRESS,
                        lastFrameLog = "AUTH Paso 1/3 recibido • Enviando reto",
                    )
                }
                repoScope.launch {
                    val reply = MutualAuthHandshake.buildVehicleChallenge(clientNonce, vehicleNonce)
                    sendEncryptedFrame(ProtocolFrame.CMD_AUTH, reply)
                }
                return
            }

            val echoedVehicleNonce = MutualAuthHandshake.parseClientVerify(frame.value)
            if (echoedVehicleNonce != null && echoedVehicleNonce == pendingServerNonce) {
                authTimeoutJob?.cancel()
                pendingServerNonce = null
                _state.update {
                    it.copy(
                        lastRxSeq = frame.seq,
                        mutualAuthStatus = MutualAuthStatus.VERIFIED,
                        statusDetail = "Autenticación mutua OK (${it.transportLabel}: ${it.connectedDeviceName})",
                        heartbeatActive = !it.failSafeActivado,
                        lastFrameLog = "AUTH MUTUA VERIFICADA (AES-128 + CRC-16)",
                    )
                }
                startVehicleNodeWatchdogAndTelemetryLoop()
                repoScope.launch {
                    sendEncryptedFrame(ProtocolFrame.CMD_AUTH, MutualAuthHandshake.buildServerReady())
                    sendCurrentVehicleTelemetry()
                }
                return
            }

            failMutualAuth("Respuesta Challenge-Response inválida desde la Consola.", isServer = true)
            return
        }

        // Bloquear cualquier comando operativo mientras no se complete la autenticación mutua
        if (current.mutualAuthStatus != MutualAuthStatus.VERIFIED &&
            frame.cmd != ProtocolFrame.CMD_STOP &&
            frame.cmd != ProtocolFrame.CMD_EMERGENCY
        ) {
            _state.update {
                it.copy(
                    lastRxSeq = frame.seq,
                    velocidadPwm = 0,
                    motoresHabilitados = false,
                    alertaOt = "COMANDO RECHAZADO: Falta completar autenticación mutua AES-128.",
                    lastFrameLog = "BLOQUEADO SIN AUTH: ${frame.cmd}",
                )
            }
            return
        }

        when (frame.cmd) {
            ProtocolFrame.CMD_HEARTBEAT -> {
                _state.update {
                    it.copy(
                        lastRxSeq = frame.seq,
                        heartbeatActive = !it.failSafeActivado,
                        heartbeatPulseToggle = !it.heartbeatPulseToggle,
                        lastFrameLog = logText,
                    )
                }
            }

            ProtocolFrame.CMD_POWER_MODE -> {
                val eco = frame.value == "1"
                currentEcoModeActive = eco
                _state.update {
                    it.copy(
                        lastRxSeq = frame.seq,
                        mcuEcoActive = eco,
                        lastFrameLog = "RX #${frame.seq} PWR=${if (eco) "ECO" else "NORMAL"}",
                    )
                }
                repoScope.launch { sendCurrentVehicleTelemetry() }
            }

            ProtocolFrame.CMD_RESET_FAILSAFE -> {
                _state.update {
                    it.copy(
                        lastRxSeq = frame.seq,
                        failSafeActivado = false,
                        velocidadPwm = 0,
                        estadoMotor = "DETENIDO",
                        alertaOt = Telemetria.ALERTA_OK,
                        heartbeatActive = true,
                        lastFrameLog = logText,
                    )
                }
                repoScope.launch { sendCurrentVehicleTelemetry() }
            }

            ProtocolFrame.CMD_ENABLE -> {
                val enabled = frame.value == "1"
                _state.update {
                    it.copy(
                        lastRxSeq = frame.seq,
                        motoresHabilitados = enabled && !it.failSafeActivado,
                        velocidadPwm = if (enabled) it.velocidadPwm else 0,
                        estadoMotor = if (enabled) it.estadoMotor else "DETENIDO",
                        lastFrameLog = logText,
                    )
                }
                repoScope.launch { sendCurrentVehicleTelemetry() }
            }

            ProtocolFrame.CMD_MODE -> {
                val modo = if (frame.value == "1") Telemetria.MODO_ASISTIDO else Telemetria.MODO_MANUAL
                _state.update {
                    it.copy(
                        lastRxSeq = frame.seq,
                        modoConduccion = modo,
                        alertaOt = if (modo == Telemetria.MODO_MANUAL) Telemetria.ALERTA_OK else it.alertaOt,
                        lastFrameLog = logText,
                    )
                }
                repoScope.launch { sendCurrentVehicleTelemetry() }
            }

            ProtocolFrame.CMD_EMERGENCY -> {
                _state.update {
                    it.copy(
                        lastRxSeq = frame.seq,
                        velocidadPwm = 0,
                        motoresHabilitados = false,
                        estadoMotor = "PARADA EMERGENCIA",
                        alertaOt = "PARADA DE EMERGENCIA ACTIVADA POR OPERADOR",
                        lastFrameLog = logText,
                    )
                }
                repoScope.launch { sendCurrentVehicleTelemetry() }
            }

            ProtocolFrame.CMD_STOP -> {
                _state.update {
                    it.copy(
                        lastRxSeq = frame.seq,
                        velocidadPwm = 0,
                        estadoMotor = if (it.failSafeActivado) "FAIL-SAFE DETENIDO" else "DETENIDO",
                        lastFrameLog = logText,
                    )
                }
                repoScope.launch { sendCurrentVehicleTelemetry() }
            }

            ProtocolFrame.CMD_FORWARD,
            ProtocolFrame.CMD_BACKWARD,
            ProtocolFrame.CMD_LEFT,
            ProtocolFrame.CMD_RIGHT,
            -> {
                val pwm = (frame.value.toIntOrNull() ?: 0).coerceIn(0, 255)
                if (current.failSafeActivado) {
                    _state.update {
                        it.copy(
                            lastRxSeq = frame.seq,
                            velocidadPwm = 0,
                            estadoMotor = "FAIL-SAFE DETENIDO",
                            alertaOt = "COMANDO RECHAZADO: Fail-Safe activo, reinicia sesión.",
                            lastFrameLog = logText,
                        )
                    }
                } else if (!current.motoresHabilitados) {
                    _state.update {
                        it.copy(
                            lastRxSeq = frame.seq,
                            velocidadPwm = 0,
                            estadoMotor = "MOTORES DESHABILITADOS",
                            lastFrameLog = logText,
                        )
                    }
                } else if (frame.cmd == ProtocolFrame.CMD_BACKWARD &&
                    current.modoConduccion == Telemetria.MODO_ASISTIDO &&
                    current.distanciaCm <= OT_INTERLOCK_DISTANCE_CM
                ) {
                    _state.update {
                        it.copy(
                            lastRxSeq = frame.seq,
                            velocidadPwm = 0,
                            estadoMotor = "BLOQUEADO OT",
                            alertaOt = "INTERBLOQUEO OT: Obstáculo a ${current.distanciaCm} cm (≤ 20 cm). Reversa bloqueada.",
                            lastFrameLog = logText,
                        )
                    }
                } else {
                    val motorLabel = when (frame.cmd) {
                        ProtocolFrame.CMD_FORWARD -> "AVANZANDO"
                        ProtocolFrame.CMD_BACKWARD -> "RETROCEDIENDO"
                        ProtocolFrame.CMD_LEFT -> "GIRANDO IZQUIERDA"
                        ProtocolFrame.CMD_RIGHT -> "GIRANDO DERECHA"
                        else -> "DETENIDO"
                    }
                    _state.update {
                        it.copy(
                            lastRxSeq = frame.seq,
                            velocidadPwm = pwm,
                            estadoMotor = motorLabel,
                            alertaOt = Telemetria.ALERTA_OK,
                            lastFrameLog = logText,
                        )
                    }
                }
                repoScope.launch { sendCurrentVehicleTelemetry() }
            }
        }
    }

    private fun handleConsoleIncomingFrame(frame: ProtocolFrame) {
        // 1. Handshake de Autenticación Mutua en la Consola Operador
        if (frame.cmd == ProtocolFrame.CMD_AUTH) {
            val challenge = MutualAuthHandshake.parseVehicleChallenge(frame.value)
            if (challenge != null) {
                val (echoedClientNonce, vehicleNonce) = challenge
                if (echoedClientNonce != pendingClientNonce) {
                    failMutualAuth("Nonce de autenticación mutua no coincide (posible suplantación).", isServer = false)
                    return
                }

                authTimeoutJob?.cancel()
                pendingClientNonce = null
                _state.update {
                    it.copy(
                        lastRxSeq = frame.seq,
                        mutualAuthStatus = MutualAuthStatus.VERIFIED,
                        statusDetail = "Autenticación mutua OK • ${it.transportLabel} (AES-128 + CRC-16)",
                        heartbeatActive = true,
                        lastFrameLog = "AUTH MUTUA VERIFICADA (AES-128-CBC + CRC-16)",
                    )
                }

                repoScope.launch {
                    val verifyPayload = MutualAuthHandshake.buildClientVerify(vehicleNonce)
                    sendEncryptedFrame(ProtocolFrame.CMD_AUTH, verifyPayload)
                    // Pausa breve para respetar enlace half-duplex del HC-05 (9600 bps)
                    delay(250.milliseconds)
                    if (currentEcoModeActive) {
                        sendEncryptedFrame(ProtocolFrame.CMD_POWER_MODE, "1")
                        delay(250.milliseconds)
                    }
                    startConsoleHeartbeatLoop()
                }
                return
            }

            if (MutualAuthHandshake.isServerReady(frame.value)) {
                _state.update {
                    it.copy(
                        lastRxSeq = frame.seq,
                        lastFrameLog = "Vehículo autenticado y listo (AES-128-CBC)",
                    )
                }
            }
            return
        }

        // Ignorar telemetría no autenticada
        if (_state.value.mutualAuthStatus != MutualAuthStatus.VERIFIED) return
        if (frame.cmd != ProtocolFrame.CMD_TELEMETRY) return

        // Formato TEL: distCm,pwm,estadoMotor,modo,failSafe01,alertaOt[,vccMv,estMa,bufPending,ecoFlag]
        val parts = frame.value.split(",")
        if (parts.size < 6) return

        val prev = _state.value
        val dist = (parts[0].toIntOrNull() ?: prev.distanciaCm).coerceIn(0, MAX_SENSOR_DISTANCE_CM)
        val pwm = (parts[1].toIntOrNull() ?: 0).coerceIn(0, 255)
        val estadoMotor = parts[2].ifBlank { "DETENIDO" }
        val modo = if (parts[3].equals(Telemetria.MODO_MANUAL, ignoreCase = true)) {
            Telemetria.MODO_MANUAL
        } else {
            Telemetria.MODO_ASISTIDO
        }
        val failSafe = parts[4] == "1"
        val alerta = parts[5].ifBlank { Telemetria.ALERTA_OK }

        val hasMcuExtra = parts.size >= 10
        val mcuVccMv = if (hasMcuExtra) (parts[6].toIntOrNull() ?: prev.mcuVccMv) else prev.mcuVccMv
        val mcuCurrentMa = if (hasMcuExtra) (parts[7].toIntOrNull() ?: prev.mcuCurrentMa) else prev.mcuCurrentMa
        val mcuPowerMw = if (hasMcuExtra && mcuVccMv > 0 && mcuCurrentMa > 0) {
            (mcuVccMv * mcuCurrentMa) / 1000
        } else {
            prev.mcuPowerMw
        }
        val mcuBufPending = if (hasMcuExtra) (parts[8].toIntOrNull() ?: 0).coerceAtLeast(0) else prev.mcuBufferPending
        val mcuEco = if (hasMcuExtra) parts[9] == "1" else prev.mcuEcoActive

        val isBufferedSync = alerta.startsWith("BUF:") || alerta.startsWith("[BUF]")
        val syncedTotal = if (isBufferedSync) prev.mcuBufferSyncedTotal + 1 else prev.mcuBufferSyncedTotal

        val isCriticalChange = isBufferedSync ||
            failSafe != prev.failSafeActivado ||
            alerta != prev.alertaOt ||
            estadoMotor != prev.estadoMotor ||
            (dist <= OT_INTERLOCK_DISTANCE_CM && prev.distanciaCm > OT_INTERLOCK_DISTANCE_CM)

        _state.update {
            it.copy(
                distanciaCm = dist,
                hasLiveSensorReading = true,
                velocidadPwm = pwm,
                estadoMotor = estadoMotor,
                modoConduccion = modo,
                failSafeActivado = failSafe,
                alertaOt = alerta,
                motoresHabilitados = !failSafe && it.motoresHabilitados,
                lastRxSeq = frame.seq,
                lastFrameLog = if (isBufferedSync) {
                    "RX #${frame.seq} [BUFFER SYNC] ${dist}cm $estadoMotor"
                } else {
                    "RX #${frame.seq} TEL ${dist}cm PWM=$pwm $estadoMotor"
                },
                hasMcuPowerTelemetry = prev.hasMcuPowerTelemetry || hasMcuExtra,
                mcuVccMv = mcuVccMv,
                mcuCurrentMa = mcuCurrentMa,
                mcuPowerMw = mcuPowerMw,
                mcuEcoActive = mcuEco,
                mcuBufferPending = mcuBufPending,
                mcuBufferSyncedTotal = syncedTotal,
            )
        }

        onTelemetryUpdate?.invoke(_state.value, isCriticalChange)
    }

    private suspend fun sendCurrentVehicleTelemetry() {
        val s = _state.value
        val safeAlert = s.alertaOt.replace(",", ";").replace("|", "_")
        val payload = "${s.distanciaCm},${s.velocidadPwm},${s.estadoMotor},${s.modoConduccion},${if (s.failSafeActivado) 1 else 0},$safeAlert"
        sendEncryptedFrame(ProtocolFrame.CMD_TELEMETRY, payload)
    }

    private fun handleUnexpectedLinkLoss(isServer: Boolean) {
        if (!linkLossHandling.compareAndSet(false, true)) return

        authTimeoutJob?.cancel()
        heartbeatJob?.cancel()
        vehicleWatchdogJob?.cancel()
        readerJob?.cancel()
        closeStreamsQuietly()

        val target = lastReconnectTarget
        val willAutoReconnect = !isManualDisconnect && target != null
        val alert = if (isServer) {
            "FAIL-SAFE ACTIVADO: Pérdida de enlace con Consola. Motores en PWM=0."
        } else {
            if (willAutoReconnect) {
                "FAIL-SAFE: Enlace perdido (PWM=0). Iniciando reconexión automática…"
            } else {
                "FAIL-SAFE: Se perdió el enlace con el vehículo. Requiere nueva conexión."
            }
        }

        _state.update {
            it.copy(
                connectionStatus = if (willAutoReconnect) ConnectionStatus.RECONNECTING else ConnectionStatus.DISCONNECTED,
                mutualAuthStatus = MutualAuthStatus.NONE,
                statusDetail = if (willAutoReconnect) {
                    "Enlace perdido (Fail-Safe) • Reconectando automáticamente…"
                } else {
                    "Enlace perdido (Fail-Safe aplicado)"
                },
                velocidadPwm = 0,
                estadoMotor = "FAIL-SAFE DETENIDO",
                motoresHabilitados = false,
                failSafeActivado = true,
                heartbeatActive = false,
                alertaOt = alert,
            )
        }

        if (!isServer) {
            onTelemetryUpdate?.invoke(_state.value, true)
        }

        if (!isManualDisconnect && target != null) {
            scheduleAutoReconnect(target)
        }
    }

    @SuppressLint("MissingPermission")
    private fun safeDeviceLabel(device: BluetoothDevice): String {
        return try {
            device.name ?: device.address
        } catch (_: SecurityException) {
            device.address
        }
    }

    /**
     * Reconexión automática con retroceso progresivo para Bluetooth SPP y Wi-Fi TCP.
     */
    private fun scheduleAutoReconnect(target: ReconnectTarget) {
        reconnectJob?.cancel()
        reconnectJob = repoScope.launch {
            when (target) {
                is ReconnectTarget.BluetoothServer -> {
                    delay(1500.milliseconds)
                    if (!isActive || isManualDisconnect) return@launch
                    openBluetoothServerListener(preserveFailSafe = true)
                }

                is ReconnectTarget.WifiServer -> {
                    delay(1500.milliseconds)
                    if (!isActive || isManualDisconnect) return@launch
                    openWifiServerListener(target.port, preserveFailSafe = true)
                }

                is ReconnectTarget.BluetoothClient -> {
                    val label = "BT SPP (${safeDeviceLabel(target.device)})"
                    retryClientReconnect(label) {
                        val btSocket = connectRfcommWithFallback(target.device)
                        activeSocket = btSocket
                        onStreamsEstablished(
                            input = btSocket.inputStream,
                            output = btSocket.outputStream,
                            peerName = safeDeviceLabel(target.device),
                            transportLabel = "Bluetooth SPP",
                            isServer = false,
                            preserveFailSafe = true,
                        )
                    }
                }

                is ReconnectTarget.WifiClient -> {
                    val label = "Wi-Fi TCP (${target.host}:${target.port})"
                    retryClientReconnect(label) {
                        val tcpSocket = Socket().apply {
                            tcpNoDelay = true
                            connect(InetSocketAddress(target.host, target.port), 5000)
                        }
                        activeTcpSocket = tcpSocket
                        onStreamsEstablished(
                            input = tcpSocket.getInputStream(),
                            output = tcpSocket.getOutputStream(),
                            peerName = "${target.host}:${target.port}",
                            transportLabel = "Wi-Fi TCP",
                            isServer = false,
                            preserveFailSafe = true,
                        )
                    }
                }
            }
        }
    }

    private suspend fun retryClientReconnect(
        label: String,
        attemptConnect: () -> Unit,
    ) {
        val maxAttempts = currentMaxReconnectAttempts
        for (attempt in 1..maxAttempts) {
            if (isManualDisconnect) return
            val backoffSec = (attempt * 2L).coerceAtMost(10L)

            _state.update {
                it.copy(
                    connectionStatus = ConnectionStatus.RECONNECTING,
                    reconnectAttempt = attempt,
                    maxReconnectAttempts = maxAttempts,
                    statusDetail = "Reconectando $label (intento $attempt/$maxAttempts en ${backoffSec}s)…",
                )
            }
            delay(backoffSec.seconds)
            if (isManualDisconnect) return

            val reconnected = try {
                attemptConnect()
                true
            } catch (_: Exception) {
                closeStreamsQuietly()
                false
            }

            if (reconnected) {
                return
            }
        }

        if (!isManualDisconnect) {
            _state.update {
                it.copy(
                    connectionStatus = ConnectionStatus.DISCONNECTED,
                    reconnectAttempt = 0,
                    statusDetail = "Reconexión agotada ($maxAttempts intentos) • Fail-Safe activo",
                    alertaOt = "FAIL-SAFE: No se pudo restablecer el enlace tras $maxAttempts intentos.",
                )
            }
        }
    }

    // ---- Comandos emitidos desde la Consola Operador ----

    fun setHoldToMove(enabled: Boolean) {
        _state.update { it.copy(holdToMove = enabled) }
    }

    fun setMotorsEnabled(enabled: Boolean) {
        val current = _state.value
        _state.update {
            it.copy(
                motoresHabilitados = enabled,
                velocidadPwm = if (enabled) it.velocidadPwm else 0,
                estadoMotor = if (enabled) it.estadoMotor else "DETENIDO",
            )
        }
        if (current.connectionStatus == ConnectionStatus.CONNECTED &&
            current.mutualAuthStatus == MutualAuthStatus.VERIFIED &&
            current.operatingMode == OperatingMode.CONSOLE_OPERATOR
        ) {
            repoScope.launch {
                sendEncryptedFrame(ProtocolFrame.CMD_ENABLE, if (enabled) "1" else "0")
                if (!enabled) {
                    sendEncryptedFrame(ProtocolFrame.CMD_STOP, "0")
                }
            }
        }
    }

    fun setDrivingMode(modo: String) {
        _state.update { it.copy(modoConduccion = modo) }
        val current = _state.value
        if (current.connectionStatus == ConnectionStatus.CONNECTED &&
            current.mutualAuthStatus == MutualAuthStatus.VERIFIED &&
            current.operatingMode == OperatingMode.CONSOLE_OPERATOR
        ) {
            repoScope.launch {
                sendEncryptedFrame(
                    ProtocolFrame.CMD_MODE,
                    if (modo == Telemetria.MODO_ASISTIDO) "1" else "0",
                )
            }
        }
    }

    fun setPwmSliderPercent(percent: Int) {
        _state.update { it.copy(pwmSliderPercent = percent.coerceIn(0, 100)) }
    }

    fun sendDriveCommand(cmd: String): String? {
        val s = _state.value
        if (s.operatingMode != OperatingMode.CONSOLE_OPERATOR) {
            return "Cambia a Modo Consola Operador para enviar comandos."
        }
        if (s.connectionStatus != ConnectionStatus.CONNECTED) {
            return "Conecta primero al vehículo vía Bluetooth SPP o Wi-Fi TCP."
        }
        if (s.mutualAuthStatus != MutualAuthStatus.VERIFIED &&
            cmd != ProtocolFrame.CMD_STOP &&
            cmd != ProtocolFrame.CMD_EMERGENCY
        ) {
            return "Esperando verificación de autenticación mutua AES-128…"
        }
        if (s.failSafeActivado) {
            return "Fail-Safe activo: reinicia la sesión antes de operar."
        }
        if (!s.motoresHabilitados && cmd != ProtocolFrame.CMD_STOP && cmd != ProtocolFrame.CMD_EMERGENCY) {
            return "Habilita el switch maestro de motores primero."
        }

        // Interbloqueo OT en reversa (<= 20 cm) si hay lectura activa del sensor
        if (cmd == ProtocolFrame.CMD_BACKWARD &&
            s.hasLiveSensorReading &&
            s.modoConduccion == Telemetria.MODO_ASISTIDO &&
            s.distanciaCm <= OT_INTERLOCK_DISTANCE_CM
        ) {
            val alert = "INTERBLOQUEO OT: Obstáculo a ${s.distanciaCm} cm (≤ 20 cm). Reversa bloqueada."
            _state.update {
                it.copy(
                    velocidadPwm = 0,
                    estadoMotor = "BLOQUEADO OT",
                    alertaOt = alert,
                )
            }
            onTelemetryUpdate?.invoke(_state.value, true)
            repoScope.launch {
                sendEncryptedFrame(ProtocolFrame.CMD_STOP, "0")
            }
            return alert
        }

        val pwmValue = if (cmd == ProtocolFrame.CMD_STOP || cmd == ProtocolFrame.CMD_EMERGENCY) {
            0
        } else {
            ((s.pwmSliderPercent / 100.0) * 255.0).toInt().coerceIn(0, 255)
        }

        repoScope.launch {
            sendEncryptedFrame(cmd, pwmValue.toString())
        }
        return null
    }

    fun triggerEmergencyStop() {
        _state.update {
            it.copy(
                motoresHabilitados = false,
                velocidadPwm = 0,
                estadoMotor = "PARADA EMERGENCIA",
                alertaOt = "PARADA DE EMERGENCIA ACTIVADA (AES-128)",
            )
        }
        onTelemetryUpdate?.invoke(_state.value, true)
        if (_state.value.connectionStatus == ConnectionStatus.CONNECTED &&
            _state.value.operatingMode == OperatingMode.CONSOLE_OPERATOR
        ) {
            repoScope.launch {
                sendEncryptedFrame(ProtocolFrame.CMD_EMERGENCY, "0")
            }
        }
    }

    fun resetFailSafeSession() {
        pauseHeartbeatForTest = false
        val current = _state.value
        if (current.connectionStatus == ConnectionStatus.CONNECTED &&
            current.mutualAuthStatus == MutualAuthStatus.VERIFIED &&
            current.operatingMode == OperatingMode.CONSOLE_OPERATOR
        ) {
            repoScope.launch {
                sendEncryptedFrame(ProtocolFrame.CMD_RESET_FAILSAFE, "0")
            }
        }
        _state.update {
            it.copy(
                failSafeActivado = false,
                estadoMotor = "DETENIDO",
                velocidadPwm = 0,
                alertaOt = Telemetria.ALERTA_OK,
            )
        }
    }

    /**
     * Solo para demostración en clase del Watchdog Fail-Safe (>1000 ms) sin apagar el Bluetooth.
     */
    fun togglePauseHeartbeatForTest(): Boolean {
        pauseHeartbeatForTest = !pauseHeartbeatForTest
        return pauseHeartbeatForTest
    }

    /**
     * Modo Nodo Vehículo (2do Android): permite ajustar en vivo la distancia simulada del sensor.
     */
    fun setSimulatedSensorDistanceCm(distanceCm: Int) {
        val clamped = distanceCm.coerceIn(2, 100)
        _state.update { it.copy(distanciaCm = clamped, hasLiveSensorReading = true) }
    }

    private suspend fun sendEncryptedFrame(cmd: String, value: String): Boolean {
        val stream = outputStream ?: return false
        return withContext(Dispatchers.IO) {
            writeMutex.withLock {
                try {
                    val seq = txSeqCounter.incrementAndGet()
                    val frame = ProtocolFrame(seq = seq, cmd = cmd, value = value)
                    val encryptedLine = frameCipher.encryptFrame(frame) + "\n"
                    stream.write(encryptedLine.toByteArray(Charsets.UTF_8))
                    stream.flush()
                    _state.update {
                        it.copy(
                            lastTxSeq = seq,
                            lastFrameLog = if (cmd == ProtocolFrame.CMD_HEARTBEAT) {
                                it.lastFrameLog
                            } else {
                                "TX #$seq $cmd=$value (AES-128)"
                            },
                        )
                    }
                    true
                } catch (_: IOException) {
                    false
                }
            }
        }
    }

    fun disconnect() {
        disconnectInternal(manual = true)
    }

    private fun disconnectInternal(manual: Boolean) {
        if (manual) {
            isManualDisconnect = true
            lastReconnectTarget = null
        }

        val streamToClose = outputStream
        val btSocketToClose = activeSocket
        val btServerToClose = serverSocket
        val tcpSocketToClose = activeTcpSocket
        val tcpServerToClose = tcpServerSocket

        outputStream = null
        activeSocket = null
        serverSocket = null
        activeTcpSocket = null
        tcpServerSocket = null

        reconnectJob?.cancel()
        authTimeoutJob?.cancel()
        connectionJob?.cancel()
        readerJob?.cancel()
        heartbeatJob?.cancel()
        vehicleWatchdogJob?.cancel()
        pauseHeartbeatForTest = false
        pendingClientNonce = null
        pendingServerNonce = null
        linkLossHandling.set(false)

        if (manual) {
            _state.update {
                it.copy(
                    connectionStatus = ConnectionStatus.DISCONNECTED,
                    mutualAuthStatus = MutualAuthStatus.NONE,
                    connectedDeviceName = "Sin conexión",
                    transportLabel = "Sin enlace",
                    statusDetail = "Desconectado",
                    reconnectAttempt = 0,
                    velocidadPwm = 0,
                    estadoMotor = "DETENIDO",
                    motoresHabilitados = false,
                    heartbeatActive = false,
                )
            }
        }

        // Cerrar sockets y enviar trama cifrada STP fuera del hilo principal
        CoroutineScope(Dispatchers.IO).launch {
            if (manual && streamToClose != null) {
                try {
                    val seq = txSeqCounter.incrementAndGet()
                    val stopFrame = ProtocolFrame(seq = seq, cmd = ProtocolFrame.CMD_STOP, value = "0")
                    val encrypted = frameCipher.encryptFrame(stopFrame) + "\n"
                    streamToClose.write(encrypted.toByteArray(Charsets.UTF_8))
                    streamToClose.flush()
                } catch (_: IOException) {
                }
            }
            try {
                streamToClose?.close()
            } catch (_: IOException) {
            }
            try {
                btSocketToClose?.close()
            } catch (_: IOException) {
            }
            try {
                btServerToClose?.close()
            } catch (_: IOException) {
            }
            try {
                tcpSocketToClose?.close()
            } catch (_: IOException) {
            }
            try {
                tcpServerToClose?.close()
            } catch (_: IOException) {
            }
        }
    }

    private fun closeStreamsQuietly() {
        try {
            outputStream?.close()
        } catch (_: IOException) {
        }
        outputStream = null

        try {
            activeSocket?.close()
        } catch (_: IOException) {
        }
        activeSocket = null

        try {
            serverSocket?.close()
        } catch (_: IOException) {
        }
        serverSocket = null

        try {
            activeTcpSocket?.close()
        } catch (_: IOException) {
        }
        activeTcpSocket = null

        try {
            tcpServerSocket?.close()
        } catch (_: IOException) {
        }
        tcpServerSocket = null
    }

    fun release() {
        disconnect()
        repoScope.cancel()
    }

    companion object {
        val SPP_UUID: UUID = UUID.fromString("00001101-0000-1000-8000-00805F9B34FB")
        private const val SERVICE_NAME = "VehiculoIoT_SPP"
        const val WIFI_TCP_PORT = 8888
        const val WATCHDOG_TIMEOUT_MS = 1000L
        const val CONSOLE_RX_TIMEOUT_MS = 2500L
        const val AUTH_TIMEOUT_MS = 6000L
        const val OT_INTERLOCK_DISTANCE_CM = 20
        const val BUZZER_ALERT_DISTANCE_CM = 30
        const val MAX_SENSOR_DISTANCE_CM = 400
    }
}
