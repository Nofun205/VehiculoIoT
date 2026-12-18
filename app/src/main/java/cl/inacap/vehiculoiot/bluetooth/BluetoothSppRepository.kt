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
import kotlin.time.Duration.Companion.milliseconds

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

enum class LinkProtocol {
    ARDUINO_HC05_PLAIN,
    SECURE_AES128
}

data class VehicleLiveState(
    val operatingMode: OperatingMode = OperatingMode.CONSOLE_OPERATOR,
    val linkProtocol: LinkProtocol = LinkProtocol.ARDUINO_HC05_PLAIN,
    val connectionStatus: ConnectionStatus = ConnectionStatus.DISCONNECTED,
    val connectedDeviceName: String = "Sin conexión",
    val statusDetail: String = "Desconectado",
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
    val lastFrameLog: String = "Sin comandos aún"
)

/**
 * Repositorio Bluetooth Clásico SPP (UUID estándar 00001101-0000-1000-8000-00805F9B34FB).
 * - Modo Consola Operador (Cliente BT SPP -> Arduino HC-05): envía comandos ASCII planos
 *   'F' (Avanzar), 'B' (Retroceder) y 'S' (Detener) compatibles con el sketch de 2 motores
 *   28BYJ-48 (10 RPM) + Sensor Grove Ultrasonic v2.0 (corte reversa <= 20 cm) + Buzzer + LCD.
 * - Modo Wi-Fi TCP / Nodo Vehículo (2do Android): usa tramas cifradas AES-128 [SEQ|CMD|VAL|CRC],
 *   Heartbeat cada 400 ms, Interbloqueo OT (<= 20 cm) y Watchdog Fail-Safe (>1000 ms).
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

    @Volatile
    private var activeProtocol: LinkProtocol = LinkProtocol.ARDUINO_HC05_PLAIN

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
        val defaultProtocol = if (mode == OperatingMode.CONSOLE_OPERATOR) {
            LinkProtocol.ARDUINO_HC05_PLAIN
        } else {
            LinkProtocol.SECURE_AES128
        }
        activeProtocol = defaultProtocol
        _state.update {
            it.copy(
                operatingMode = mode,
                linkProtocol = defaultProtocol,
                connectionStatus = ConnectionStatus.DISCONNECTED,
                connectedDeviceName = "Sin conexión",
                statusDetail = if (mode == OperatingMode.CONSOLE_OPERATOR) {
                    "Modo Consola listo para conectar a HC-05 (F / B / S)"
                } else {
                    "Modo Nodo Vehículo listo para escuchar"
                },
                hasLiveSensorReading = mode == OperatingMode.VEHICLE_NODE_SIMULATOR,
                velocidadPwm = 0,
                estadoMotor = "DETENIDO",
                failSafeActivado = false,
                alertaOt = Telemetria.ALERTA_OK,
                heartbeatActive = false
            )
        }
    }

    /**
     * Modo Consola Operador: conecta como cliente Bluetooth SPP a Arduino + HC-05 (protocolo F / B / S).
     */
    @SuppressLint("MissingPermission")
    fun connectToDevice(device: BluetoothDevice) {
        disconnect()
        activeProtocol = LinkProtocol.ARDUINO_HC05_PLAIN
        _state.update {
            it.copy(
                operatingMode = OperatingMode.CONSOLE_OPERATOR,
                linkProtocol = LinkProtocol.ARDUINO_HC05_PLAIN,
                connectionStatus = ConnectionStatus.CONNECTING,
                connectedDeviceName = device.name ?: device.address,
                statusDetail = "Conectando vía Bluetooth SPP (HC-05) a ${device.name ?: device.address}…",
                hasLiveSensorReading = false,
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

                val socket = connectRfcommWithFallback(device)
                activeSocket = socket
                onStreamsEstablished(
                    input = socket.inputStream,
                    output = socket.outputStream,
                    peerName = device.name ?: device.address,
                    transportLabel = "Bluetooth SPP (HC-05)",
                    isServer = false,
                    protocol = LinkProtocol.ARDUINO_HC05_PLAIN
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
                    protocol = LinkProtocol.SECURE_AES128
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
        activeProtocol = LinkProtocol.SECURE_AES128
        _state.update {
            it.copy(
                operatingMode = OperatingMode.VEHICLE_NODE_SIMULATOR,
                linkProtocol = LinkProtocol.SECURE_AES128,
                connectionStatus = ConnectionStatus.LISTENING,
                connectedDeviceName = "Esperando Consola…",
                statusDetail = "Servidor SPP escuchando (UUID 1101)…",
                hasLiveSensorReading = true,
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
                    isServer = true,
                    protocol = LinkProtocol.SECURE_AES128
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
        activeProtocol = LinkProtocol.SECURE_AES128
        val localIp = getLocalIpv4Address() ?: "IP Wi-Fi no detectada"
        _state.update {
            it.copy(
                operatingMode = OperatingMode.VEHICLE_NODE_SIMULATOR,
                linkProtocol = LinkProtocol.SECURE_AES128,
                connectionStatus = ConnectionStatus.LISTENING,
                connectedDeviceName = "$localIp:$port",
                statusDetail = "Servidor Wi-Fi TCP en $localIp:$port — esperando Consola…",
                hasLiveSensorReading = true,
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
                    isServer = true,
                    protocol = LinkProtocol.SECURE_AES128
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
        protocol: LinkProtocol
    ) {
        outputStream = output
        activeProtocol = protocol
        txSeqCounter.set(0L)
        lastRxSeq = 0L
        lastRxTimestampMs = System.currentTimeMillis()
        pauseHeartbeatForTest = false

        val isPlainArduino = protocol == LinkProtocol.ARDUINO_HC05_PLAIN

        _state.update {
            it.copy(
                linkProtocol = protocol,
                connectionStatus = ConnectionStatus.CONNECTED,
                connectedDeviceName = peerName,
                statusDetail = when {
                    isPlainArduino -> "Conectado vía $transportLabel • Comandos F / B / S"
                    isServer -> "Consola conectada vía $transportLabel: $peerName"
                    else -> "Conectado vía $transportLabel a $peerName"
                },
                hasLiveSensorReading = !isPlainArduino,
                motoresHabilitados = isPlainArduino || it.motoresHabilitados,
                velocidadPwm = 0,
                estadoMotor = if (isPlainArduino) "DETENIDO (S)" else "DETENIDO",
                failSafeActivado = false,
                alertaOt = Telemetria.ALERTA_OK,
                heartbeatActive = true,
                lastTxSeq = 0,
                lastRxSeq = 0,
                lastFrameLog = if (isPlainArduino) {
                    "Enlace HC-05 activo • Listo para enviar F / B / S"
                } else {
                    "Enlace AES-128 ($transportLabel) activo"
                }
            )
        }

        if (isPlainArduino) {
            startPlainArduinoReaderLoop(input)
            repoScope.launch {
                // Garantiza estado inicial seguro (detenido y buzzer apagado) al conectar
                sendPlainArduinoCommand(
                    cmdChar = CMD_CHAR_STOP,
                    motorLabel = "DETENIDO (S)",
                    activePwm = 0,
                    alertText = Telemetria.ALERTA_OK,
                    logTelemetry = true
                )
            }
        } else {
            startReaderLoop(input, isServer)
            if (isServer) {
                startVehicleNodeWatchdogAndTelemetryLoop()
            } else {
                startConsoleHeartbeatLoop()
            }
        }
    }

    /**
     * Lector para Arduino HC-05 en protocolo plano (F / B / S).
     * Acepta telemetría simple de distancia desde Arduino, por ejemplo:
     *   - "D:45" / "DIST:45" / "45"
     *   - "D:999" o "SIN_ECO" (sin eco > 350 cm)
     *   - "OBSTACULO" / "ALERTA"
     */
    private fun startPlainArduinoReaderLoop(inputStream: InputStream) {
        readerJob?.cancel()
        readerJob = repoScope.launch {
            try {
                val reader = BufferedReader(InputStreamReader(inputStream, Charsets.UTF_8))
                while (isActive) {
                    val line = reader.readLine() ?: break
                    val trimmed = line.trim()
                    if (trimmed.isEmpty()) continue

                    lastRxTimestampMs = System.currentTimeMillis()
                    lastRxSeq += 1L

                    val upper = trimmed.uppercase()
                    val isNoEcho = upper.contains("SIN_ECO") || upper.contains("---")
                    val parsedDist = Regex("(\\d{1,3})").find(trimmed)?.groupValues?.getOrNull(1)?.toIntOrNull()
                    val isObstacleMsg = upper.contains("OBSTACULO") || upper.contains("ALERTA")
                    val hasDistValue = isNoEcho || parsedDist != null

                    var isCriticalEvent = false
                    _state.update { current ->
                        val updatedDist = when {
                            isNoEcho -> MAX_GROVE_DISTANCE_CM
                            parsedDist == null -> current.distanciaCm
                            parsedDist >= 999 -> MAX_GROVE_DISTANCE_CM
                            else -> parsedDist.coerceIn(0, MAX_GROVE_DISTANCE_CM)
                        }
                        val isNearObstacle = isObstacleMsg ||
                            (hasDistValue && updatedDist <= OT_INTERLOCK_DISTANCE_CM)
                        val isReversing = current.estadoMotor.startsWith("RETROCEDIENDO")
                        val stopForObstacle = isNearObstacle && isReversing

                        val updatedAlert = when {
                            isNearObstacle -> "OBSTÁCULO DETECTADO: $updatedDist cm (≤ $OT_INTERLOCK_DISTANCE_CM cm)"
                            hasDistValue && updatedDist <= 60 -> "PRECAUCIÓN: Objeto a $updatedDist cm (zona alerta rápida)"
                            hasDistValue && updatedDist <= 100 -> "PROXIMIDAD: Objeto a $updatedDist cm (zona alerta lenta)"
                            hasDistValue -> Telemetria.ALERTA_OK
                            else -> current.alertaOt
                        }
                        val updatedMotor = if (stopForObstacle) {
                            "DETENIDO POR OBSTÁCULO"
                        } else {
                            current.estadoMotor
                        }

                        isCriticalEvent = isNearObstacle ||
                            (updatedMotor != current.estadoMotor) ||
                            (updatedAlert != current.alertaOt)

                        current.copy(
                            distanciaCm = updatedDist,
                            hasLiveSensorReading = current.hasLiveSensorReading || hasDistValue,
                            velocidadPwm = if (stopForObstacle) 0 else current.velocidadPwm,
                            estadoMotor = updatedMotor,
                            alertaOt = updatedAlert,
                            lastRxSeq = lastRxSeq,
                            lastFrameLog = "RX HC-05: $trimmed"
                        )
                    }

                    if (hasDistValue || isObstacleMsg) {
                        onTelemetryUpdate?.invoke(_state.value, isCriticalEvent)
                    }
                }
                handleUnexpectedLinkLoss(isServer = false)
            } catch (_: IOException) {
                if (isActive) {
                    handleUnexpectedLinkLoss(isServer = false)
                }
            }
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

                delay(HEARTBEAT_INTERVAL_MS.milliseconds)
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
                    // Verificar Interbloqueo OT en tiempo real si el obstáculo se acerca en reversa (<= 20 cm)
                    val current = _state.value
                    if (current.estadoMotor.startsWith("RETROCEDIENDO") &&
                        current.modoConduccion == Telemetria.MODO_ASISTIDO &&
                        current.distanciaCm <= OT_INTERLOCK_DISTANCE_CM
                    ) {
                        _state.update {
                            it.copy(
                                velocidadPwm = 0,
                                estadoMotor = "BLOQUEADO OT",
                                alertaOt = "INTERBLOQUEO OT: Obstáculo a ${current.distanciaCm} cm (≤ 20 cm). Reversa bloqueada."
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
                delay(200.milliseconds)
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

    fun setHoldToMove(enabled: Boolean) {
        _state.update { it.copy(holdToMove = enabled) }
    }

    fun setMotorsEnabled(enabled: Boolean) {
        val current = _state.value
        val isPlainArduino = current.linkProtocol == LinkProtocol.ARDUINO_HC05_PLAIN
        _state.update {
            it.copy(
                motoresHabilitados = enabled,
                velocidadPwm = if (enabled) it.velocidadPwm else 0,
                estadoMotor = when {
                    enabled -> it.estadoMotor
                    isPlainArduino -> "DETENIDO (S)"
                    else -> "DETENIDO"
                }
            )
        }
        if (current.connectionStatus == ConnectionStatus.CONNECTED &&
            current.operatingMode == OperatingMode.CONSOLE_OPERATOR
        ) {
            repoScope.launch {
                if (isPlainArduino) {
                    if (!enabled) {
                        sendPlainArduinoCommand(
                            cmdChar = CMD_CHAR_STOP,
                            motorLabel = "DETENIDO (S)",
                            activePwm = 0,
                            alertText = Telemetria.ALERTA_OK,
                            logTelemetry = true
                        )
                    }
                } else {
                    sendEncryptedFrame(ProtocolFrame.CMD_ENABLE, if (enabled) "1" else "0")
                    if (!enabled) {
                        sendEncryptedFrame(ProtocolFrame.CMD_STOP, "0")
                    }
                }
            }
        }
    }

    fun setDrivingMode(modo: String) {
        _state.update { it.copy(modoConduccion = modo) }
        val current = _state.value
        if (current.connectionStatus == ConnectionStatus.CONNECTED &&
            current.operatingMode == OperatingMode.CONSOLE_OPERATOR &&
            current.linkProtocol == LinkProtocol.SECURE_AES128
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
                    alertaOt = alert
                )
            }
            onTelemetryUpdate?.invoke(_state.value, true)
            repoScope.launch {
                if (s.linkProtocol == LinkProtocol.ARDUINO_HC05_PLAIN) {
                    sendPlainArduinoCommand(CMD_CHAR_STOP, "BLOQUEADO OT", 0, alert, logTelemetry = false)
                } else {
                    sendEncryptedFrame(ProtocolFrame.CMD_STOP, "0")
                }
            }
            return alert
        }

        if (s.linkProtocol == LinkProtocol.ARDUINO_HC05_PLAIN) {
            when (cmd) {
                ProtocolFrame.CMD_FORWARD -> {
                    repoScope.launch {
                        sendPlainArduinoCommand(
                            cmdChar = CMD_CHAR_FORWARD,
                            motorLabel = "AVANZANDO (F)",
                            activePwm = STEPPER_ACTIVE_PWM,
                            alertText = Telemetria.ALERTA_OK,
                            logTelemetry = true
                        )
                    }
                }

                ProtocolFrame.CMD_BACKWARD -> {
                    repoScope.launch {
                        sendPlainArduinoCommand(
                            cmdChar = CMD_CHAR_BACKWARD,
                            motorLabel = "RETROCEDIENDO (B)",
                            activePwm = STEPPER_ACTIVE_PWM,
                            alertText = Telemetria.ALERTA_OK,
                            logTelemetry = true
                        )
                    }
                }

                ProtocolFrame.CMD_STOP -> {
                    repoScope.launch {
                        sendPlainArduinoCommand(
                            cmdChar = CMD_CHAR_STOP,
                            motorLabel = "DETENIDO (S)",
                            activePwm = 0,
                            alertText = Telemetria.ALERTA_OK,
                            logTelemetry = true
                        )
                    }
                }

                ProtocolFrame.CMD_EMERGENCY -> {
                    triggerEmergencyStop()
                }

                ProtocolFrame.CMD_LEFT, ProtocolFrame.CMD_RIGHT -> {
                    return "El vehículo Arduino solo admite Avanzar (F), Retroceder (B) y Detener (S)."
                }
            }
            return null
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
        val isPlainArduino = _state.value.linkProtocol == LinkProtocol.ARDUINO_HC05_PLAIN
        _state.update {
            it.copy(
                motoresHabilitados = false,
                velocidadPwm = 0,
                estadoMotor = if (isPlainArduino) "PARADA EMERGENCIA (S)" else "PARADA EMERGENCIA",
                alertaOt = if (isPlainArduino) {
                    "PARADA DE EMERGENCIA ACTIVADA ('S')"
                } else {
                    "PARADA DE EMERGENCIA ACTIVADA"
                }
            )
        }
        onTelemetryUpdate?.invoke(_state.value, true)
        if (_state.value.connectionStatus == ConnectionStatus.CONNECTED &&
            _state.value.operatingMode == OperatingMode.CONSOLE_OPERATOR
        ) {
            repoScope.launch {
                if (isPlainArduino) {
                    sendPlainArduinoCommand(
                        cmdChar = CMD_CHAR_STOP,
                        motorLabel = "PARADA EMERGENCIA (S)",
                        activePwm = 0,
                        alertText = "PARADA DE EMERGENCIA ACTIVADA ('S')",
                        logTelemetry = false
                    )
                } else {
                    sendEncryptedFrame(ProtocolFrame.CMD_EMERGENCY, "0")
                }
            }
        }
    }

    fun resetFailSafeSession() {
        pauseHeartbeatForTest = false
        val current = _state.value
        if (current.connectionStatus == ConnectionStatus.CONNECTED &&
            current.operatingMode == OperatingMode.CONSOLE_OPERATOR
        ) {
            repoScope.launch {
                if (current.linkProtocol == LinkProtocol.ARDUINO_HC05_PLAIN) {
                    sendPlainArduinoCommand(
                        cmdChar = CMD_CHAR_STOP,
                        motorLabel = "DETENIDO (S)",
                        activePwm = 0,
                        alertText = Telemetria.ALERTA_OK,
                        logTelemetry = true
                    )
                } else {
                    sendEncryptedFrame(ProtocolFrame.CMD_RESET_FAILSAFE, "0")
                }
            }
        }
        _state.update {
            it.copy(
                failSafeActivado = false,
                estadoMotor = if (it.linkProtocol == LinkProtocol.ARDUINO_HC05_PLAIN) "DETENIDO (S)" else "DETENIDO",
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
     * Modo Nodo Vehículo (2do Android): permite ajustar en vivo la distancia simulada del sensor.
     */
    fun setSimulatedSensorDistanceCm(distanceCm: Int) {
        val clamped = distanceCm.coerceIn(2, 100)
        _state.update { it.copy(distanciaCm = clamped, hasLiveSensorReading = true) }
    }

    private suspend fun sendPlainArduinoCommand(
        cmdChar: Char,
        motorLabel: String,
        activePwm: Int,
        alertText: String,
        logTelemetry: Boolean
    ): Boolean {
        val stream = outputStream ?: return false
        val ok = withContext(Dispatchers.IO) {
            writeMutex.withLock {
                try {
                    stream.write(cmdChar.code)
                    stream.flush()
                    true
                } catch (_: IOException) {
                    false
                }
            }
        }
        if (!ok) {
            handleUnexpectedLinkLoss(isServer = false)
            return false
        }

        val seq = txSeqCounter.incrementAndGet()
        _state.update {
            it.copy(
                velocidadPwm = activePwm.coerceIn(0, 255),
                estadoMotor = motorLabel,
                alertaOt = alertText,
                lastTxSeq = seq,
                lastFrameLog = "TX #$seq '$cmdChar' → $motorLabel"
            )
        }
        if (logTelemetry) {
            onTelemetryUpdate?.invoke(_state.value, true)
        }
        return true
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
        val protocolBeforeClose = activeProtocol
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

        connectionJob?.cancel()
        readerJob?.cancel()
        heartbeatJob?.cancel()
        vehicleWatchdogJob?.cancel()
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

        // Cerrar sockets y enviar 'S' de parada fuera del hilo principal (evita NetworkOnMainThreadException / ANR)
        CoroutineScope(Dispatchers.IO).launch {
            if (protocolBeforeClose == LinkProtocol.ARDUINO_HC05_PLAIN && streamToClose != null) {
                try {
                    streamToClose.write(CMD_CHAR_STOP.code)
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
        const val HEARTBEAT_INTERVAL_MS = 400L
        const val WATCHDOG_TIMEOUT_MS = 1000L
        const val CONSOLE_RX_TIMEOUT_MS = 2500L
        const val OT_INTERLOCK_DISTANCE_CM = 20
        const val MAX_GROVE_DISTANCE_CM = 350
        const val STEPPER_RPM = 10
        const val STEPPER_ACTIVE_PWM = 170
        const val CMD_CHAR_FORWARD = 'F'
        const val CMD_CHAR_BACKWARD = 'B'
        const val CMD_CHAR_STOP = 'S'
    }
}
