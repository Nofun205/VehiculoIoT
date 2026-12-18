package cl.inacap.vehiculoiot.security

import java.security.SecureRandom
import java.util.Locale
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlin.io.encoding.Base64

/**
 * Trama estructurada de comunicaciones IoT: [SEQ|CMD|VAL|CRC]
 * - SEQ: número de secuencia incremental (anti-replay)
 * - CMD: comando corto (AUTH, HB, FWD, BWD, LFT, RGT, STP, EMG, MOD, ENB, RST, PWR, TEL)
 * - VAL: valor o payload sin caracteres reservados '|', '[', ']'
 * - CRC: CRC-16/CCITT (4 dígitos hexadecimales) para verificación de integridad
 */
data class ProtocolFrame(
    val seq: Long,
    val cmd: String,
    val value: String,
) {
    companion object {
        const val CMD_AUTH = "AUTH"
        const val CMD_HEARTBEAT = "HB"
        const val CMD_FORWARD = "FWD"
        const val CMD_BACKWARD = "BWD"
        const val CMD_LEFT = "LFT"
        const val CMD_RIGHT = "RGT"
        const val CMD_STOP = "STP"
        const val CMD_EMERGENCY = "EMG"
        const val CMD_MODE = "MOD"
        const val CMD_ENABLE = "ENB"
        const val CMD_RESET_FAILSAFE = "RST"
        const val CMD_POWER_MODE = "PWR"
        const val CMD_TELEMETRY = "TEL"
    }
}

/**
 * Handshake Challenge-Response de autenticación mutua en 3 pasos sobre AES-128-CBC + CRC-16:
 * 1) Consola -> Vehículo: AUTH  C:<nonceConsola>
 * 2) Vehículo -> Consola: AUTH  V:<nonceConsola>:<nonceVehiculo>
 * 3) Consola -> Vehículo: AUTH  OK:<nonceVehiculo>
 * (Opcional confirmación de estado: Vehículo -> Consola: AUTH READY)
 */
object MutualAuthHandshake {

    private val secureRandom = SecureRandom()
    private val hexNonceRegex = Regex("^[0-9A-F]{8}$")

    fun generateNonceHex(): String {
        val value = secureRandom.nextInt()
        return String.format(Locale.ROOT, "%08X", value)
    }

    fun isValidNonce(nonce: String): Boolean = hexNonceRegex.matches(nonce.trim().uppercase(Locale.ROOT))

    fun buildClientHello(clientNonce: String): String =
        "C:${clientNonce.trim().uppercase(Locale.ROOT)}"

    fun parseClientHello(value: String): String? {
        val trimmed = value.trim().uppercase(Locale.ROOT)
        if (!trimmed.startsWith("C:")) return null
        val nonce = trimmed.removePrefix("C:")
        return if (isValidNonce(nonce)) nonce else null
    }

    fun buildVehicleChallenge(clientNonce: String, vehicleNonce: String): String =
        "V:${clientNonce.trim().uppercase(Locale.ROOT)}:${vehicleNonce.trim().uppercase(Locale.ROOT)}"

    fun parseVehicleChallenge(value: String): Pair<String, String>? {
        val trimmed = value.trim().uppercase(Locale.ROOT)
        if (!trimmed.startsWith("V:")) return null
        val parts = trimmed.removePrefix("V:").split(":")
        if (parts.size != 2) return null
        val clientNonce = parts[0]
        val vehicleNonce = parts[1]
        return if (isValidNonce(clientNonce) && isValidNonce(vehicleNonce)) {
            clientNonce to vehicleNonce
        } else {
            null
        }
    }

    fun buildClientVerify(vehicleNonce: String): String =
        "OK:${vehicleNonce.trim().uppercase(Locale.ROOT)}"

    fun parseClientVerify(value: String): String? {
        val trimmed = value.trim().uppercase(Locale.ROOT)
        if (!trimmed.startsWith("OK:")) return null
        val nonce = trimmed.removePrefix("OK:")
        return if (isValidNonce(nonce)) nonce else null
    }

    fun isServerReady(value: String): Boolean = value.trim().equals("READY", ignoreCase = true)

    fun buildServerReady(): String = "READY"
}

sealed interface FrameDecodeResult {
    data class Valid(val frame: ProtocolFrame) : FrameDecodeResult
    data class InvalidCrypto(val reason: String) : FrameDecodeResult
    data class InvalidFormat(val raw: String) : FrameDecodeResult
    data class InvalidCrc(val expected: String, val received: String) : FrameDecodeResult
    data class ReplayDetected(val receivedSeq: Long, val lastAcceptedSeq: Long) : FrameDecodeResult
}

object FrameCodec {

    fun encodePlain(frame: ProtocolFrame): String {
        val sanitizedVal = frame.value.replace("|", "_").replace("[", "").replace("]", "")
        val body = "${frame.seq}|${frame.cmd}|$sanitizedVal"
        val crc = computeCrc16Hex(body)
        return "[$body|$crc]"
    }

    fun decodePlain(rawText: String, lastAcceptedSeq: Long): FrameDecodeResult {
        val trimmed = rawText.trim()
        if (!trimmed.startsWith("[") || !trimmed.endsWith("]")) {
            return FrameDecodeResult.InvalidFormat(trimmed)
        }
        val content = trimmed.substring(1, trimmed.length - 1)
        val parts = content.split("|")
        if (parts.size != 4) {
            return FrameDecodeResult.InvalidFormat(trimmed)
        }

        val seq = parts[0].toLongOrNull() ?: return FrameDecodeResult.InvalidFormat(trimmed)
        val cmd = parts[1].trim()
        val value = parts[2]
        val receivedCrc = parts[3].trim().uppercase(Locale.ROOT)

        val body = "${parts[0]}|${parts[1]}|${parts[2]}"
        val expectedCrc = computeCrc16Hex(body)
        if (expectedCrc != receivedCrc) {
            return FrameDecodeResult.InvalidCrc(expected = expectedCrc, received = receivedCrc)
        }

        if (seq <= lastAcceptedSeq) {
            return FrameDecodeResult.ReplayDetected(receivedSeq = seq, lastAcceptedSeq = lastAcceptedSeq)
        }

        return FrameDecodeResult.Valid(ProtocolFrame(seq = seq, cmd = cmd, value = value))
    }

    /**
     * CRC-16/CCITT-FALSE (polinomio 0x1021, valor inicial 0xFFFF).
     * Idéntico al cálculo usado en el firmware Arduino (.ino).
     */
    fun computeCrc16Hex(input: String): String {
        var crc = 0xFFFF
        val bytes = input.toByteArray(Charsets.UTF_8)
        for (byte in bytes) {
            crc = crc xor ((byte.toInt() and 0xFF) shl 8)
            repeat(8) {
                crc = if ((crc and 0x8000) != 0) {
                    ((crc shl 1) xor 0x1021) and 0xFFFF
                } else {
                    (crc shl 1) and 0xFFFF
                }
            }
        }
        return String.format(Locale.ROOT, "%04X", crc)
    }
}

/**
 * Cifrado simétrico AES-128-CBC con IV aleatorio de 16 bytes por trama y codificación Base64.
 * Compatible con API 24+ (Android 7.0+) y con el firmware Arduino (.ino).
 * Formato transmitido en línea: Base64(IV[16] || Ciphertext)
 */
class Aes128FrameCipher(keyBytes: ByteArray) {

    init {
        require(keyBytes.size == 16) { "AES-128 requiere una clave de exactamente 16 bytes." }
    }

    private val secretKeySpec = SecretKeySpec(keyBytes, "AES")
    private val secureRandom = SecureRandom()

    fun encryptFrame(frame: ProtocolFrame): String {
        val plainText = FrameCodec.encodePlain(frame)
        val iv = ByteArray(16).also { secureRandom.nextBytes(it) }
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, secretKeySpec, IvParameterSpec(iv))
        val cipherBytes = cipher.doFinal(plainText.toByteArray(Charsets.UTF_8))

        val combined = ByteArray(iv.size + cipherBytes.size)
        System.arraycopy(iv, 0, combined, 0, iv.size)
        System.arraycopy(cipherBytes, 0, combined, iv.size, cipherBytes.size)

        return Base64.encode(combined)
    }

    fun decryptAndValidate(wireLine: String, lastAcceptedSeq: Long): FrameDecodeResult {
        val plainText = try {
            val combined = Base64.decode(wireLine.trim())
            if (combined.size <= 16) {
                return FrameDecodeResult.InvalidCrypto("Payload AES demasiado corto.")
            }
            val iv = combined.copyOfRange(0, 16)
            val cipherBytes = combined.copyOfRange(16, combined.size)

            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, secretKeySpec, IvParameterSpec(iv))
            String(cipher.doFinal(cipherBytes), Charsets.UTF_8)
        } catch (e: Exception) {
            return FrameDecodeResult.InvalidCrypto(e.message ?: "Error al descifrar AES-128.")
        }

        return FrameCodec.decodePlain(plainText, lastAcceptedSeq)
    }

    companion object {
        private const val TRANSFORMATION = "AES/CBC/PKCS5Padding"
    }
}
