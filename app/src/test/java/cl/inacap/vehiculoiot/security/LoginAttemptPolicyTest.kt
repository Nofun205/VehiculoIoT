package cl.inacap.vehiculoiot.security

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LoginAttemptPolicyTest {

    @Test
    fun firstTwoFailedAttemptsDecrementRemainingWithoutLockout() {
        val first = LoginAttemptPolicy.recordFailure(storedFailedAttempts = 0, storedLocked = false)
        assertFalse(first.isLocked)
        assertEquals(1, first.failedAttempts)
        assertEquals(2, first.remainingAttempts)

        val second = LoginAttemptPolicy.recordFailure(
            storedFailedAttempts = first.failedAttempts,
            storedLocked = first.isLocked,
        )
        assertFalse(second.isLocked)
        assertEquals(2, second.failedAttempts)
        assertEquals(1, second.remainingAttempts)
    }

    @Test
    fun thirdFailedAttemptPermanentlyLocksAccount() {
        val third = LoginAttemptPolicy.recordFailure(storedFailedAttempts = 2, storedLocked = false)
        assertTrue(third.isLocked)
        assertEquals(LoginAttemptPolicy.MAX_FAILED_ATTEMPTS, third.failedAttempts)
        assertEquals(0, third.remainingAttempts)
    }

    @Test
    fun lockedAccountRemainsPermanentlyLockedUntilExplicitReset() {
        val evaluated = LoginAttemptPolicy.evaluate(storedFailedAttempts = 3, storedLocked = true)
        assertTrue(evaluated.isLocked)
        assertEquals(0, evaluated.remainingAttempts)

        val evaluatedFromAttemptsOnly = LoginAttemptPolicy.evaluate(
            storedFailedAttempts = 3,
            storedLocked = false,
        )
        assertTrue(evaluatedFromAttemptsOnly.isLocked)
        assertEquals(0, evaluatedFromAttemptsOnly.remainingAttempts)

        val extraFailure = LoginAttemptPolicy.recordFailure(
            storedFailedAttempts = 3,
            storedLocked = true,
        )
        assertTrue(extraFailure.isLocked)
        assertEquals(LoginAttemptPolicy.MAX_FAILED_ATTEMPTS, extraFailure.failedAttempts)
        assertEquals(0, extraFailure.remainingAttempts)
    }

    @Test
    fun emailKeyHashNormalizesCaseAndWhitespace() {
        val hash1 = LoginAttemptPolicy.emailKeyHash("  Operador@INACAP.cl ")
        val hash2 = LoginAttemptPolicy.emailKeyHash("operador@inacap.cl")
        val hashOther = LoginAttemptPolicy.emailKeyHash("admin@inacap.cl")

        assertEquals(hash1, hash2)
        assertNotEquals(hash1, hashOther)
    }
}
