package cl.inacap.vehiculoiot.bluetooth

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothServerSocket
import android.bluetooth.BluetoothSocket
import android.content.Context
import cl.inacap.vehiculoiot.model.Telemetria
import cl.inacap.vehiculoiot.security.Aes128FrameCipher
import cl.inacap.vehiculoiot.security.FrameDecodeResult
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
import java.util.concurrent.atomic.AtomicLong

enum class OperatingMode {
    CONSOLE_OPERATOR,
    VEHICLE_NODE_SIMULATOR
}

enum class ConnectionStatus {
    DISCONNECTED,
    LISTENING,
    CONNECTING,
    CONNECTED,
    ERROR
}

data class VehicleLiveState(
    val operatingMode: OperatingMode = OperatingMode.CONSOLE_OPERATOR,
    val connectionStatus: ConnectionStatus = ConnectionStatus.DISCONNECTED,
    val connectedDeviceName: String = "Sin conexión",
    val statusDetail: String = "Desconectado",
    val distanciaCm: Int = 50,
    val velocidadPwm: Int = 0,
    val pwmSliderPercent: Int = 60,
    val estadoMotor: String = "DETENIDO",
    val modoConduccion: String = Telemetria.MODO_ASISTIDO,
    val motoresHabilitados: Boolean = false,
    val failSafeActivado: Boolean = false,
    val alertaOt: String = Telemetria.ALERTA_OK,
    val heartbeatActive: Boolean = false,
    val heartbeatPulseToggle: Boolean = false,
    val lastTxSeq: Long = 0,
    val lastRxSeq: Long = 0,
    val lastFrameLog: String = "Sin tramas aún"
)

/**
 * Repositorio Bluetooth Clásico SPP (UUID estándar 00001101-0000-1000-8000-00805F9B34FB).
 * - Modo Consola Operador (Cliente SPP): conecta a Arduino/HC-05 o a un 2do Android en Modo Nodo Vehículo,
 *   envía tramas cifradas AES-128 [SEQ|CMD|VAL|CRC], emite Heartbeat cada 400 ms y procesa telemetría.
 * - Modo Nodo Vehículo (Servidor SPP): escucha conexiones entrantes en un 2do Android, descifra y valida
 *   CRC + anti-replay, aplica Interbloqueo OT (<15 cm en Asistido) y Watchdog Fail-Safe (>1000 ms sin latido).
 */
class BluetoothSppRepository(context: Context) {

    private val appContext = context.applicationContext
    private val bluetoothManager = appContext.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
    private val bluetoothAdapter: BluetoothAdapter? = bluetoothManager?.adapter
    private val sessionManager = SecureSessionManager(appContext)
    private val frameCipher = Aes128FrameCipher(sessionManager.getOrInitAes128Key())

    private val repoScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val writeMutex = Mutex()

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

    private val txSeqCounter = AtomicLong(0L)

    @Volatile
    private var lastRxSeq: Long = 0L

    @Volatile
    private var lastRxTimestampMs: Long = 0L

    @Volatile
    private var pauseHeartbeatForTest: Boolean = false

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

    fun setOperatingMode(mode: OperatingMode) {
        if (_state.value.operatingMode == mode) return
        disconnect()
        _state.update {
            it.copy(
                operatingMode = mode,
                connectionStatus = ConnectionStatus.DISCONNECTED,
                connectedDeviceName = "Sin conexión",
                statusDetail = if (mode == OperatingMode.CONSOLE_OPERATOR) {
                    "Modo Consola listo para conectar"
                } else {
                    "Modo Nodo Vehículo listo para escuchar"
                },
                velocidadPwm = 0,
                estadoMotor = "DETENIDO",
                failSafeActivado = false,
                alertaOt = Telemetria.ALERTA_OK,
                heartbeatActive = false
            )
        }
    }

    /**
     * Modo Consola Operador: conecta como cliente Bluetooth SPP a HC-05 o 2do Android.
     */
    @SuppressLint("MissingPermission")
    fun connectToDevice(device: BluetoothDevice) {
        disconnect()
        _state.update {
            it.copy(
                operatingMode = OperatingMode.CONSOLE_OPERATOR,
                connectionStatus = ConnectionStatus.CONNECTING,
                connectedDeviceName = device.name ?: device.address,
                statusDetail = "Conectando vía SPP a ${device.name ?: device.address}…",
                failSafeActivado = false,
                alertaOt = Telemetria.ALERTA_OK
            )
        }

        connectionJob = repoScope.launch {
            try {
                try {
                    bluetoothAdapter?.cancelDiscovery()
                } catch (_: SecurityException) {
                    // Ignorar si no tiene permiso SCAN en dispositivo antiguo
                }

                val socket = device.createRfcommSocketToServiceRecord(SPP_UUID)
                socket.connect()
                activeSocket = socket
                onStreamsEstablished(
                    input = socket.inputStream,
                    output = socket.outputStream,
                    peerName = device.name ?: device.address,
                    transportLabel = "Bluetooth SPP",
                    isServer = false
                )
            } catch (e: Exception) {
                closeStreamsQuietly()
                _state.update {
                    it.copy(
                        connectionStatus = ConnectionStatus.ERROR,
                        statusDetail = "Error al conectar: ${e.localizedMessage ?: "sin respuesta SPP"}",
                        heartbeatActive = false
                    )
                }
            }
        }
    }

    /**
     * Modo Consola Operador (Cliente Wi-Fi TCP): conecta por red local al Nodo Vehículo
     * (ideal para conectar Emulador PC <-> Celular físico o 2 celulares en el mismo Wi-Fi).
     */
    fun connectToWifiHost(host: String, port: Int = WIFI_TCP_PORT) {
        val cleanHost = host.trim()
        if (cleanHost.isEmpty()) return
        disconnect()
        _state.update {
            it.copy(
                operatingMode = OperatingMode.CONSOLE_OPERATOR,
                connectionStatus = ConnectionStatus.CONNECTING,
                connectedDeviceName = "$cleanHost:$port",
                statusDetail = "Conectando vía Wi-Fi TCP a $cleanHost:$port…",
                failSafeActivado = false,
                alertaOt = Telemetria.ALERTA_OK
            )
        }

        connectionJob = repoScope.launch {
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
                    isServer = false
                )
            } catch (e: Exception) {
                closeStreamsQuietly()
                _state.update {
                    it.copy(
                        connectionStatus = ConnectionStatus.ERROR,
                        statusDetail = "Error Wi-Fi TCP: ${e.localizedMessage ?: "no se pudo conectar"}",
                        heartbeatActive = false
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
        disconnect()
        _state.update {
            it.copy(
                operatingMode = OperatingMode.VEHICLE_NODE_SIMULATOR,
                connectionStatus = ConnectionStatus.LISTENING,
                connectedDeviceName = "Esperando Consola…",
                statusDetail = "Servidor SPP escuchando (UUID 1101)…",
                velocidadPwm = 0,
                estadoMotor = "DETENIDO",
                failSafeActivado = false,
                alertaOt = Telemetria.ALERTA_OK,
                heartbeatActive = false
            )
        }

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
                    isServer = true
                )
            } catch (e: Exception) {
                if (isActive) {
                    closeStreamsQuietly()
                    _state.update {
                        it.copy(
                            connectionStatus = ConnectionStatus.ERROR,
                            statusDetail = "Servidor SPP detenido: ${e.localizedMessage ?: "error"}",
                            heartbeatActive = false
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
        disconnect()
        val localIp = getLocalIpv4Address() ?: "IP Wi-Fi no detectada"
        _state.update {
            it.copy(
                operatingMode = OperatingMode.VEHICLE_NODE_SIMULATOR,
                connectionStatus = ConnectionStatus.LISTENING,
                connectedDeviceName = "$localIp:$port",
                statusDetail = "Servidor Wi-Fi TCP en $localIp:$port — esperando Consola…",
                velocidadPwm = 0,
                estadoMotor = "DETENIDO",
                failSafeActivado = false,
                alertaOt = Telemetria.ALERTA_OK,
                heartbeatActive = false
            )
        }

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
                    isServer = true
                )
            } catch (e: Exception) {
                if (isActive) {
                    closeStreamsQuietly()
                    _state.update {
                        it.copy(
                            connectionStatus = ConnectionStatus.ERROR,
                            statusDetail = "Servidor Wi-Fi TCP detenido: ${e.localizedMessage ?: "error"}",
                            heartbeatActive = false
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
            candidates.firstOrNull { it.first.startsWith("wlan") }?.second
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
        isServer: Boolean
    ) {
        outputStream = output
        txSeqCounter.set(0L)
        lastRxSeq = 0L
        lastRxTimestampMs = System.currentTimeMillis()
        pauseHeartbeatForTest = false

        _state.update {
            it.copy(
                connectionStatus = ConnectionStatus.CONNECTED,
                connectedDeviceName = peerName,
                statusDetail = if (isServer) {
                    "Consola conectada vía $transportLabel: $peerName"
                } else {
                    "Conectado vía $transportLabel a $peerName"
                },
                failSafeActivado = false,
                alertaOt = Telemetria.ALERTA_OK,
                heartbeatActive = true,
                lastTxSeq = 0,
                lastRxSeq = 0,
                lastFrameLog = "Enlace AES-128 ($transportLabel) activo"
            )
        }

        startReaderLoop(input, isServer)
        if (isServer) {
            startVehicleNodeWatchdogAndTelemetryLoop()
        } else {
            startConsoleHeartbeatLoop()
        }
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
                                    lastFrameLog = "REPLAY DESCARTADO SEQ=${decoded.receivedSeq}"
                                )
                            }
                            onTelemetryUpdate?.invoke(_state.value, true)
                        }

                        is FrameDecodeResult.InvalidCrc -> {
                            val alert = "ALERTA INTEGRIDAD: CRC inválido (esp=${decoded.expected}, rec=${decoded.received})"
                            _state.update {
                                it.copy(
                                    alertaOt = alert,
                                    lastFrameLog = "CRC INVÁLIDO"
                                )
                            }
                            onTelemetryUpdate?.invoke(_state.value, true)
                        }

                        is FrameDecodeResult.InvalidCrypto -> {
                            _state.update {
                                it.copy(
                                    alertaOt = "ALERTA AES-128: Trama corrupta o clave distinta",
                                    lastFrameLog = "ERROR AES-128"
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
     * Modo Consola: envía Heartbeat automático cada 400 ms y detecta pérdida de telemetría.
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
                            heartbeatPulseToggle = !it.heartbeatPulseToggle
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
                            alertaOt = "ADVERTENCIA OT: Sin telemetría del vehículo (${silentMs}ms)"
                        )
                    }
                }

                delay(HEARTBEAT_INTERVAL_MS)
            }
        }
    }

    /**
     * Modo Nodo Vehículo (2do Android): Watchdog Fail-Safe 1000 ms + envío periódico de telemetría HC-SR04.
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
                            alertaOt = "FAIL-SAFE ACTIVADO: Watchdog Timeout (>1000 ms). Requiere nueva sesión."
                        )
                    }
                    if (!wasAlreadyFailSafe) {
                        sendCurrentVehicleTelemetry()
                    }
                } else {
                    // Verificar Interbloqueo OT en tiempo real si el obstáculo se acerca mientras avanza
                    val current = _state.value
                    if (current.estadoMotor == "AVANZANDO" &&
                        current.modoConduccion == Telemetria.MODO_ASISTIDO &&
                        current.distanciaCm < OT_INTERLOCK_DISTANCE_CM
                    ) {
                        _state.update {
                            it.copy(
                                velocidadPwm = 0,
                                estadoMotor = "BLOQUEADO OT",
                                alertaOt = "INTERBLOQUEO OT: Obstáculo a ${current.distanciaCm} cm (<15 cm). Avance bloqueado."
                            )
                        }
                        sendCurrentVehicleTelemetry()
                    }
                }

                // Enviar telemetría hacia la consola cada 400 ms (2 ciclos de 200 ms)
                tickCounter++
                if (tickCounter % 2 == 0) {
                    sendCurrentVehicleTelemetry()
                }
                delay(200L)
            }
        }
    }

    private fun handleServerIncomingCommand(frame: ProtocolFrame) {
        val current = _state.value
        val logText = "RX #${frame.seq} ${frame.cmd}=${frame.value}"

        when (frame.cmd) {
            ProtocolFrame.CMD_HEARTBEAT -> {
                _state.update {
                    it.copy(
                        lastRxSeq = frame.seq,
                        heartbeatActive = !it.failSafeActivado,
                        heartbeatPulseToggle = !it.heartbeatPulseToggle,
                        lastFrameLog = logText
                    )
                }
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
                        lastFrameLog = logText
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
                        lastFrameLog = logText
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
                        lastFrameLog = logText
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
                        lastFrameLog = logText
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
                        lastFrameLog = logText
                    )
                }
                repoScope.launch { sendCurrentVehicleTelemetry() }
            }

            ProtocolFrame.CMD_FORWARD,
            ProtocolFrame.CMD_BACKWARD,
            ProtocolFrame.CMD_LEFT,
            ProtocolFrame.CMD_RIGHT -> {
                val pwm = (frame.value.toIntOrNull() ?: 0).coerceIn(0, 255)
                if (current.failSafeActivado) {
                    _state.update {
                        it.copy(
                            lastRxSeq = frame.seq,
                            velocidadPwm = 0,
                            estadoMotor = "FAIL-SAFE DETENIDO",
                            alertaOt = "COMANDO RECHAZADO: Fail-Safe activo, reinicia sesión.",
                            lastFrameLog = logText
                        )
                    }
                } else if (!current.motoresHabilitados) {
                    _state.update {
                        it.copy(
                            lastRxSeq = frame.seq,
                            velocidadPwm = 0,
                            estadoMotor = "MOTORES DESHABILITADOS",
                            lastFrameLog = logText
                        )
                    }
                } else if (frame.cmd == ProtocolFrame.CMD_FORWARD &&
                    current.modoConduccion == Telemetria.MODO_ASISTIDO &&
                    current.distanciaCm < OT_INTERLOCK_DISTANCE_CM
                ) {
                    _state.update {
                        it.copy(
                            lastRxSeq = frame.seq,
                            velocidadPwm = 0,
                            estadoMotor = "BLOQUEADO OT",
                            alertaOt = "INTERBLOQUEO OT: Obstáculo a ${current.distanciaCm} cm (<15 cm). Avance bloqueado.",
                            lastFrameLog = logText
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
                            lastFrameLog = logText
                        )
                    }
                }
                repoScope.launch { sendCurrentVehicleTelemetry() }
            }
        }
    }

    private fun handleConsoleIncomingFrame(frame: ProtocolFrame) {
        if (frame.cmd != ProtocolFrame.CMD_TELEMETRY) return

        // Formato TEL: distCm,pwm,estadoMotor,modo,failSafe01,alertaOt
        val parts = frame.value.split(",", limit = 6)
        if (parts.size < 6) return

        val prev = _state.value
        val dist = (parts[0].toIntOrNull() ?: prev.distanciaCm).coerceIn(0, 400)
        val pwm = (parts[1].toIntOrNull() ?: 0).coerceIn(0, 255)
        val estadoMotor = parts[2].ifBlank { "DETENIDO" }
        val modo = parts[3].ifBlank { prev.modoConduccion }
        val failSafe = parts[4] == "1"
        val alerta = parts[5].ifBlank { Telemetria.ALERTA_OK }

        val isCriticalChange = failSafe != prev.failSafeActivado ||
            alerta != prev.alertaOt ||
            estadoMotor != prev.estadoMotor ||
            (dist < OT_INTERLOCK_DISTANCE_CM && prev.distanciaCm >= OT_INTERLOCK_DISTANCE_CM)

        _state.update {
            it.copy(
                distanciaCm = dist,
                velocidadPwm = pwm,
                estadoMotor = estadoMotor,
                modoConduccion = modo,
                failSafeActivado = failSafe,
                alertaOt = alerta,
                motoresHabilitados = if (failSafe) false else it.motoresHabilitados,
                lastRxSeq = frame.seq,
                lastFrameLog = "RX #${frame.seq} TEL ${dist}cm PWM=$pwm $estadoMotor"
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
        closeStreamsQuietly()
        val alert = if (isServer) {
            "FAIL-SAFE ACTIVADO: Pérdida de conexión Bluetooth con Consola. Motores en PWM=0."
        } else {
            "FAIL-SAFE: Se perdió el enlace Bluetooth con el vehículo. Requiere nueva conexión."
        }
        _state.update {
            it.copy(
                connectionStatus = ConnectionStatus.DISCONNECTED,
                statusDetail = "Enlace perdido (Fail-Safe aplicado)",
                velocidadPwm = 0,
                estadoMotor = "FAIL-SAFE DETENIDO",
                motoresHabilitados = false,
                failSafeActivado = true,
                heartbeatActive = false,
                alertaOt = alert
            )
        }
        if (!isServer) {
            onTelemetryUpdate?.invoke(_state.value, true)
        }
    }

    // ---- Comandos emitidos desde la Consola Operador ----

    fun setMotorsEnabled(enabled: Boolean) {
        _state.update {
            it.copy(
                motoresHabilitados = enabled,
                velocidadPwm = if (enabled) it.velocidadPwm else 0,
                estadoMotor = if (enabled) it.estadoMotor else "DETENIDO"
            )
        }
        if (_state.value.connectionStatus == ConnectionStatus.CONNECTED &&
            _state.value.operatingMode == OperatingMode.CONSOLE_OPERATOR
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
        if (_state.value.connectionStatus == ConnectionStatus.CONNECTED &&
            _state.value.operatingMode == OperatingMode.CONSOLE_OPERATOR
        ) {
            repoScope.launch {
                sendEncryptedFrame(
                    ProtocolFrame.CMD_MODE,
                    if (modo == Telemetria.MODO_ASISTIDO) "1" else "0"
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
            return "Conecta primero al vehículo vía Bluetooth SPP."
        }
        if (s.failSafeActivado) {
            return "Fail-Safe activo: reinicia la sesión antes de operar."
        }
        if (!s.motoresHabilitados && cmd != ProtocolFrame.CMD_STOP && cmd != ProtocolFrame.CMD_EMERGENCY) {
            return "Habilita el switch maestro de motores primero."
        }
        if (cmd == ProtocolFrame.CMD_FORWARD &&
            s.modoConduccion == Telemetria.MODO_ASISTIDO &&
            s.distanciaCm < OT_INTERLOCK_DISTANCE_CM
        ) {
            val alert = "INTERBLOQUEO OT: Obstáculo a ${s.distanciaCm} cm (<15 cm). Avance bloqueado."
            _state.update {
                it.copy(
                    velocidadPwm = 0,
                    estadoMotor = "BLOQUEADO OT",
                    alertaOt = alert
                )
            }
            onTelemetryUpdate?.invoke(_state.value, true)
            repoScope.launch { sendEncryptedFrame(ProtocolFrame.CMD_STOP, "0") }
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
                alertaOt = "PARADA DE EMERGENCIA ACTIVADA"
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
        if (_state.value.connectionStatus == ConnectionStatus.CONNECTED &&
            _state.value.operatingMode == OperatingMode.CONSOLE_OPERATOR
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
                alertaOt = Telemetria.ALERTA_OK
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
     * Modo Nodo Vehículo (2do Android): permite ajustar en vivo la distancia simulada del HC-SR04.
     */
    fun setSimulatedSensorDistanceCm(distanceCm: Int) {
        val clamped = distanceCm.coerceIn(2, 100)
        _state.update { it.copy(distanciaCm = clamped) }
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
                            }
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
        connectionJob?.cancel()
        readerJob?.cancel()
        heartbeatJob?.cancel()
        vehicleWatchdogJob?.cancel()
        closeStreamsQuietly()
        pauseHeartbeatForTest = false
        _state.update {
            it.copy(
                connectionStatus = ConnectionStatus.DISCONNECTED,
                connectedDeviceName = "Sin conexión",
                statusDetail = "Desconectado",
                velocidadPwm = 0,
                estadoMotor = "DETENIDO",
                motoresHabilitados = false,
                heartbeatActive = false
            )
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
        const val HEARTBEAT_INTERVAL_MS = 400L
        const val WATCHDOG_TIMEOUT_MS = 1000L
        const val CONSOLE_RX_TIMEOUT_MS = 2500L
        const val OT_INTERLOCK_DISTANCE_CM = 15
    }
}
