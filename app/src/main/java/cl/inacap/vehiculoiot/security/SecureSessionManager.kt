package cl.inacap.vehiculoiot.security

import android.content.Context
import android.content.SharedPreferences
import android.util.Base64
import androidx.core.content.edit
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import cl.inacap.vehiculoiot.model.Usuario

/**
 * Gestor de resguardo seguro alineado con ISO/IEC 27400:
 * utiliza Android Keystore (AES256-GCM MasterKey) + EncryptedSharedPreferences
 * para almacenar metadatos de sesión y la clave simétrica AES-128 del enlace Bluetooth
 * sin guardar credenciales en texto plano.
 */
@Suppress("DEPRECATION")
class SecureSessionManager(context: Context) {

    private val appContext = context.applicationContext

    private val masterKey: MasterKey = MasterKey.Builder(appContext)
        .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
        .build()

    private val prefs: SharedPreferences = EncryptedSharedPreferences.create(
        appContext,
        PREFS_FILE_NAME,
        masterKey,
        EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
        EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
    )

    fun saveSession(usuario: Usuario) {
        prefs.edit {
            putString(KEY_UID, usuario.uid)
            putString(KEY_EMAIL, usuario.email)
            putString(KEY_NOMBRE, usuario.nombre)
            putString(KEY_ROL, usuario.rol)
            putLong(KEY_LOGIN_TIMESTAMP, System.currentTimeMillis())
        }
    }

    fun getUid(): String? = prefs.getString(KEY_UID, null)

    fun getEmail(): String? = prefs.getString(KEY_EMAIL, null)

    fun getNombre(): String? = prefs.getString(KEY_NOMBRE, null)

    fun clearSession() {
        prefs.edit {
            remove(KEY_UID)
            remove(KEY_EMAIL)
            remove(KEY_NOMBRE)
            remove(KEY_ROL)
            remove(KEY_LOGIN_TIMESTAMP)
        }
    }

    /**
     * Obtiene la clave simétrica AES-128 (16 bytes) resguardada en EncryptedSharedPreferences.
     * Si no existe aún, inicializa la clave compartida por defecto del prototipo (compatible con Arduino/HC-05).
     */
    fun getOrInitAes128Key(): ByteArray {
        val stored = prefs.getString(KEY_AES_128_B64, null)
        if (!stored.isNullOrBlank()) {
            val decoded = Base64.decode(stored, Base64.NO_WRAP)
            if (decoded.size == 16) return decoded
        }
        val defaultKey = DEFAULT_PROTOTYPE_AES_KEY.toByteArray(Charsets.UTF_8)
        saveAes128Key(defaultKey)
        return defaultKey
    }

    fun saveAes128Key(keyBytes: ByteArray) {
        require(keyBytes.size == 16) { "La clave AES-128 debe tener exactamente 16 bytes." }
        val encoded = Base64.encodeToString(keyBytes, Base64.NO_WRAP)
        prefs.edit {
            putString(KEY_AES_128_B64, encoded)
        }
    }

    /**
     * Evalúa el estado de intentos fallidos / bloqueo de cuenta para un correo específico.
     * Los contadores se resguardan cifrados en EncryptedSharedPreferences usando el hash SHA-256 del correo.
     */
    fun getLoginLockoutState(email: String, nowMs: Long = System.currentTimeMillis()): LoginLockoutState {
        if (email.isBlank()) return LoginLockoutState()
        val hash = LoginAttemptPolicy.emailKeyHash(email)
        val attemptsKey = KEY_FAILED_ATTEMPTS_PREFIX + hash
        val lockedUntilKey = KEY_LOCKED_UNTIL_PREFIX + hash

        val storedAttempts = prefs.getInt(attemptsKey, 0)
        val storedLockedUntil = prefs.getLong(lockedUntilKey, 0L)
        val evaluated = LoginAttemptPolicy.evaluate(storedAttempts, storedLockedUntil, nowMs)

        // Limpia persistencia si el bloqueo ya expiró
        if (storedLockedUntil > 0L && !evaluated.isLocked) {
            prefs.edit {
                remove(attemptsKey)
                remove(lockedUntilKey)
            }
        }
        return evaluated
    }

    /**
     * Registra un intento fallido de inicio de sesión. Al alcanzar el 3.er intento,
     * bloquea el acceso para ese correo durante [LoginAttemptPolicy.LOCKOUT_DURATION_MS].
     */
    fun recordFailedLoginAttempt(email: String, nowMs: Long = System.currentTimeMillis()): LoginLockoutState {
        if (email.isBlank()) return LoginLockoutState()
        val hash = LoginAttemptPolicy.emailKeyHash(email)
        val attemptsKey = KEY_FAILED_ATTEMPTS_PREFIX + hash
        val lockedUntilKey = KEY_LOCKED_UNTIL_PREFIX + hash

        val storedAttempts = prefs.getInt(attemptsKey, 0)
        val storedLockedUntil = prefs.getLong(lockedUntilKey, 0L)
        val updated = LoginAttemptPolicy.recordFailure(storedAttempts, storedLockedUntil, nowMs)

        prefs.edit {
            putInt(attemptsKey, updated.failedAttempts)
            putLong(lockedUntilKey, updated.lockedUntilMs)
        }
        return updated
    }

    /**
     * Fuerza el bloqueo de cuenta local (por ejemplo cuando Firebase Auth responde TooManyRequests).
     */
    fun enforceAccountLockout(email: String, nowMs: Long = System.currentTimeMillis()): LoginLockoutState {
        if (email.isBlank()) return LoginLockoutState()
        val hash = LoginAttemptPolicy.emailKeyHash(email)
        val lockedUntil = nowMs + LoginAttemptPolicy.LOCKOUT_DURATION_MS
        prefs.edit {
            putInt(KEY_FAILED_ATTEMPTS_PREFIX + hash, LoginAttemptPolicy.MAX_FAILED_ATTEMPTS)
            putLong(KEY_LOCKED_UNTIL_PREFIX + hash, lockedUntil)
        }
        return LoginLockoutState(
            failedAttempts = LoginAttemptPolicy.MAX_FAILED_ATTEMPTS,
            lockedUntilMs = lockedUntil,
            isLocked = true,
            remainingLockMs = LoginAttemptPolicy.LOCKOUT_DURATION_MS,
            remainingAttempts = 0,
        )
    }

    /**
     * Restablece los intentos fallidos y levanta el bloqueo para el correo indicado
     * (tras login exitoso o rehabilitación por un administrador).
     */
    fun resetFailedLoginAttempts(email: String) {
        if (email.isBlank()) return
        val hash = LoginAttemptPolicy.emailKeyHash(email)
        prefs.edit {
            remove(KEY_FAILED_ATTEMPTS_PREFIX + hash)
            remove(KEY_LOCKED_UNTIL_PREFIX + hash)
        }
    }

    companion object {
        private const val PREFS_FILE_NAME = "vehiculo_iot_secure_prefs"
        private const val KEY_UID = "session_uid"
        private const val KEY_EMAIL = "session_email"
        private const val KEY_NOMBRE = "session_nombre"
        private const val KEY_ROL = "session_rol"
        private const val KEY_LOGIN_TIMESTAMP = "session_login_ts"
        private const val KEY_AES_128_B64 = "bt_aes128_key_b64"
        private const val KEY_FAILED_ATTEMPTS_PREFIX = "login_failed_attempts_"
        private const val KEY_LOCKED_UNTIL_PREFIX = "login_locked_until_"

        // Clave simétrica de 16 bytes (128 bits) compartida con el firmware Arduino / Nodo Vehículo.
        private const val DEFAULT_PROTOTYPE_AES_KEY = "INACAP_IOT_27400"
    }
}
