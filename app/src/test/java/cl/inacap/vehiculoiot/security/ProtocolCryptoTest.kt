package cl.inacap.vehiculoiot.security

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ProtocolCryptoTest {

    private val testKey = "INACAP_IOT_27400".toByteArray(Charsets.UTF_8)
    private val cipher = Aes128FrameCipher(testKey)

    @Test
    fun encryptAndDecryptValidFrame_returnsOriginalFrame() {
        val original = ProtocolFrame(seq = 1L, cmd = ProtocolFrame.CMD_FORWARD, value = "180")
        val encrypted = cipher.encryptFrame(original)

        val result = cipher.decryptAndValidate(encrypted, lastAcceptedSeq = 0L)
        assertTrue(result is FrameDecodeResult.Valid)
        val decoded = (result as FrameDecodeResult.Valid).frame
        assertEquals(original, decoded)
    }

    @Test
    fun encryptSameFrameTwice_producesDistinctCiphertextsDueToRandomIv() {
        val frame = ProtocolFrame(seq = 5L, cmd = ProtocolFrame.CMD_HEARTBEAT, value = "0")
        val c1 = cipher.encryptFrame(frame)
        val c2 = cipher.encryptFrame(frame)
        assertNotEquals(c1, c2)
    }

    @Test
    fun decodeFrameWithTamperedCrc_returnsInvalidCrc() {
        val plain = "[2|FWD|200|DEAD]"
        val result = FrameCodec.decodePlain(plain, lastAcceptedSeq = 1L)
        assertTrue(result is FrameDecodeResult.InvalidCrc)
    }

    @Test
    fun decodeReplayedSequence_returnsReplayDetected() {
        val frame = ProtocolFrame(seq = 10L, cmd = ProtocolFrame.CMD_FORWARD, value = "150")
        val encrypted = cipher.encryptFrame(frame)

        // Primera vez con lastAcceptedSeq = 9 -> válida
        val first = cipher.decryptAndValidate(encrypted, lastAcceptedSeq = 9L)
        assertTrue(first is FrameDecodeResult.Valid)

        // Reenvío (replay) con lastAcceptedSeq = 10 -> bloqueado
        val replay = cipher.decryptAndValidate(encrypted, lastAcceptedSeq = 10L)
        assertTrue(replay is FrameDecodeResult.ReplayDetected)
    }

    @Test
    fun decryptWithDifferentKey_returnsInvalidCrypto() {
        val wrongCipher = Aes128FrameCipher("CLAVE_INCORRECTA".toByteArray(Charsets.UTF_8))
        val encrypted = cipher.encryptFrame(ProtocolFrame(1L, ProtocolFrame.CMD_STOP, "0"))
        val result = wrongCipher.decryptAndValidate(encrypted, lastAcceptedSeq = 0L)
        assertTrue(result is FrameDecodeResult.InvalidCrypto)
    }

    @Test
    fun mutualAuthHandshake_fullThreeStepChallengeResponseSucceeds() {
        val clientNonce = MutualAuthHandshake.generateNonceHex()
        assertTrue(MutualAuthHandshake.isValidNonce(clientNonce))

        // Paso 1: Consola -> Vehículo
        val hello = MutualAuthHandshake.buildClientHello(clientNonce)
        val parsedClientNonce = MutualAuthHandshake.parseClientHello(hello)
        assertEquals(clientNonce, parsedClientNonce)

        // Paso 2: Vehículo -> Consola
        val vehicleNonce = MutualAuthHandshake.generateNonceHex()
        val challenge = MutualAuthHandshake.buildVehicleChallenge(parsedClientNonce!!, vehicleNonce)
        val parsedChallenge = MutualAuthHandshake.parseVehicleChallenge(challenge)
        assertNotNull(parsedChallenge)
        assertEquals(clientNonce, parsedChallenge!!.first)
        assertEquals(vehicleNonce, parsedChallenge.second)

        // Paso 3: Consola -> Vehículo
        val verify = MutualAuthHandshake.buildClientVerify(parsedChallenge.second)
        val parsedVerify = MutualAuthHandshake.parseClientVerify(verify)
        assertEquals(vehicleNonce, parsedVerify)

        assertTrue(MutualAuthHandshake.isServerReady(MutualAuthHandshake.buildServerReady()))
    }

    @Test
    fun mutualAuthHandshake_rejectsMalformedNonces() {
        assertFalse(MutualAuthHandshake.isValidNonce("1234"))
        assertFalse(MutualAuthHandshake.isValidNonce("ZZZZZZZZ"))
        assertNull(MutualAuthHandshake.parseClientHello("C:INVALID"))
        assertNull(MutualAuthHandshake.parseVehicleChallenge("V:12345678"))
        assertNull(MutualAuthHandshake.parseClientVerify("OK:SHORT"))
    }
}
