package cl.inacap.vehiculoiot.security

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LoginAttemptPolicyTest {

    @Test
    fun firstTwoFailedAttemptsDecrementRemainingWithoutLockout() {
        val now = 1_000_000L

        val first = LoginAttemptPolicy.recordFailure(0, 0L, now)
        assertFalse(first.isLocked)
        assertEquals(1, first.failedAttempts)
        assertEquals(2, first.remainingAttempts)

        val second = LoginAttemptPolicy.recordFailure(first.failedAttempts, first.lockedUntilMs, now + 1000L)
        assertFalse(second.isLocked)
        assertEquals(2, second.failedAttempts)
        assertEquals(1, second.remainingAttempts)
    }

    @Test
    fun thirdFailedAttemptLocksAccountForLockoutDuration() {
        val now = 2_000_000L

        val third = LoginAttemptPolicy.recordFailure(2, 0L, now)
        assertTrue(third.isLocked)
        assertEquals(LoginAttemptPolicy.MAX_FAILED_ATTEMPTS, third.failedAttempts)
        assertEquals(0, third.remainingAttempts)
        assertEquals(now + LoginAttemptPolicy.LOCKOUT_DURATION_MS, third.lockedUntilMs)
        assertEquals(LoginAttemptPolicy.LOCKOUT_DURATION_MS, third.remainingLockMs)
    }

    @Test
    fun evaluateRemainsLockedBeforeExpirationAndUnlocksAfterExpiration() {
        val lockedAt = 5_000_000L
        val lockedUntil = lockedAt + LoginAttemptPolicy.LOCKOUT_DURATION_MS

        val whileLocked = LoginAttemptPolicy.evaluate(3, lockedUntil, lockedAt + 60_000L)
        assertTrue(whileLocked.isLocked)
        assertEquals(LoginAttemptPolicy.LOCKOUT_DURATION_MS - 60_000L, whileLocked.remainingLockMs)

        val afterExpiration = LoginAttemptPolicy.evaluate(3, lockedUntil, lockedUntil + 1L)
        assertFalse(afterExpiration.isLocked)
        assertEquals(0, afterExpiration.failedAttempts)
        assertEquals(LoginAttemptPolicy.MAX_FAILED_ATTEMPTS, afterExpiration.remainingAttempts)
    }

    @Test
    fun emailKeyHashNormalizesCaseAndWhitespace() {
        val hash1 = LoginAttemptPolicy.emailKeyHash("  Operador@INACAP.cl ")
        val hash2 = LoginAttemptPolicy.emailKeyHash("operador@inacap.cl")
        val hashOther = LoginAttemptPolicy.emailKeyHash("admin@inacap.cl")

        assertEquals(hash1, hash2)
        assertNotEquals(hash1, hashOther)
    }

    @Test
    fun formatRemainingTimeFormatsMinutesAndSeconds() {
        assertEquals("15 min", LoginAttemptPolicy.formatRemainingTime(15 * 60 * 1000L))
        assertEquals("2 min 30 s", LoginAttemptPolicy.formatRemainingTime(150_000L))
        assertEquals("45 s", LoginAttemptPolicy.formatRemainingTime(45_000L))
    }
}
