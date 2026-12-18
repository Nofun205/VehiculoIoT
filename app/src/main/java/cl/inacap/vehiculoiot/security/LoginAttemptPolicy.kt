package cl.inacap.vehiculoiot.security

import java.security.MessageDigest
import java.util.Locale

data class LoginLockoutState(
    val failedAttempts: Int = 0,
    val lockedUntilMs: Long = 0L,
    val isLocked: Boolean = false,
    val remainingLockMs: Long = 0L,
    val remainingAttempts: Int = LoginAttemptPolicy.MAX_FAILED_ATTEMPTS,
)

/**
 * Política de protección contra fuerza bruta (ISO/IEC 27400):
 * permite un máximo de [MAX_FAILED_ATTEMPTS] intentos fallidos consecutivos por correo
 * antes de bloquear el acceso durante [LOCKOUT_DURATION_MS].
 */
object LoginAttemptPolicy {

    const val MAX_FAILED_ATTEMPTS = 3
    const val LOCKOUT_DURATION_MS = 15L * 60L * 1000L // 15 minutos

    fun normalizeEmail(email: String): String = email.trim().lowercase(Locale.ROOT)

    /**
     * Genera un identificador SHA-256 del correo normalizado para evitar guardar correos
     * como claves en texto plano dentro de SharedPreferences.
     */
    fun emailKeyHash(email: String): String {
        val normalized = normalizeEmail(email)
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(normalized.toByteArray(Charsets.UTF_8))
        return digest.joinToString(separator = "") { byte ->
            "%02x".format(Locale.ROOT, byte)
        }
    }

    fun evaluate(
        storedFailedAttempts: Int,
        storedLockedUntilMs: Long,
        nowMs: Long,
    ): LoginLockoutState {
        if (storedLockedUntilMs > nowMs) {
            return LoginLockoutState(
                failedAttempts = MAX_FAILED_ATTEMPTS,
                lockedUntilMs = storedLockedUntilMs,
                isLocked = true,
                remainingLockMs = storedLockedUntilMs - nowMs,
                remainingAttempts = 0,
            )
        }

        // Si el bloqueo ya expiró, el contador vuelve a 0 automáticamente.
        val effectiveAttempts = if (storedLockedUntilMs > 0L) {
            0
        } else {
            storedFailedAttempts.coerceIn(0, MAX_FAILED_ATTEMPTS)
        }

        return LoginLockoutState(
            failedAttempts = effectiveAttempts,
            lockedUntilMs = 0L,
            isLocked = false,
            remainingLockMs = 0L,
            remainingAttempts = (MAX_FAILED_ATTEMPTS - effectiveAttempts).coerceAtLeast(0),
        )
    }

    fun recordFailure(
        storedFailedAttempts: Int,
        storedLockedUntilMs: Long,
        nowMs: Long,
    ): LoginLockoutState {
        val current = evaluate(storedFailedAttempts, storedLockedUntilMs, nowMs)
        if (current.isLocked) return current

        val newAttempts = current.failedAttempts + 1
        return if (newAttempts >= MAX_FAILED_ATTEMPTS) {
            val lockedUntil = nowMs + LOCKOUT_DURATION_MS
            LoginLockoutState(
                failedAttempts = MAX_FAILED_ATTEMPTS,
                lockedUntilMs = lockedUntil,
                isLocked = true,
                remainingLockMs = LOCKOUT_DURATION_MS,
                remainingAttempts = 0,
            )
        } else {
            LoginLockoutState(
                failedAttempts = newAttempts,
                lockedUntilMs = 0L,
                isLocked = false,
                remainingLockMs = 0L,
                remainingAttempts = MAX_FAILED_ATTEMPTS - newAttempts,
            )
        }
    }

    fun formatRemainingTime(remainingMs: Long): String {
        val totalSeconds = ((remainingMs.coerceAtLeast(0L) + 999L) / 1000L).coerceAtLeast(1L)
        val minutes = totalSeconds / 60L
        val seconds = totalSeconds % 60L
        return when {
            minutes > 0L && seconds > 0L -> "$minutes min $seconds s"
            minutes > 0L -> "$minutes min"
            else -> "$seconds s"
        }
    }
}
