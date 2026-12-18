package cl.inacap.vehiculoiot.security

import java.security.MessageDigest
import java.util.Locale

data class LoginLockoutState(
    val failedAttempts: Int = 0,
    val isLocked: Boolean = false,
    val remainingAttempts: Int = LoginAttemptPolicy.MAX_FAILED_ATTEMPTS,
)

/**
 * Política de protección contra fuerza bruta (ISO/IEC 27400):
 * permite un máximo de [MAX_FAILED_ATTEMPTS] intentos fallidos consecutivos por correo.
 * Al alcanzar el 3.er intento fallido, la cuenta queda bloqueada completamente
 * hasta que un administrador la desbloquee desde el Panel de Administración.
 */
object LoginAttemptPolicy {

    const val MAX_FAILED_ATTEMPTS = 3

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
        storedLocked: Boolean,
    ): LoginLockoutState {
        if (storedLocked || storedFailedAttempts >= MAX_FAILED_ATTEMPTS) {
            return LoginLockoutState(
                failedAttempts = MAX_FAILED_ATTEMPTS,
                isLocked = true,
                remainingAttempts = 0,
            )
        }

        val effectiveAttempts = storedFailedAttempts.coerceIn(0, MAX_FAILED_ATTEMPTS - 1)
        return LoginLockoutState(
            failedAttempts = effectiveAttempts,
            isLocked = false,
            remainingAttempts = MAX_FAILED_ATTEMPTS - effectiveAttempts,
        )
    }

    fun recordFailure(
        storedFailedAttempts: Int,
        storedLocked: Boolean,
    ): LoginLockoutState {
        val current = evaluate(storedFailedAttempts, storedLocked)
        if (current.isLocked) return current

        val newAttempts = current.failedAttempts + 1
        return if (newAttempts >= MAX_FAILED_ATTEMPTS) {
            LoginLockoutState(
                failedAttempts = MAX_FAILED_ATTEMPTS,
                isLocked = true,
                remainingAttempts = 0,
            )
        } else {
            LoginLockoutState(
                failedAttempts = newAttempts,
                isLocked = false,
                remainingAttempts = MAX_FAILED_ATTEMPTS - newAttempts,
            )
        }
    }
}
