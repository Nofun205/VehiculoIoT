package cl.inacap.vehiculoiot.security

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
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
}
