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

    fun getRol(): String? = prefs.getString(KEY_ROL, null)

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

    companion object {
        private const val PREFS_FILE_NAME = "vehiculo_iot_secure_prefs"
        private const val KEY_UID = "session_uid"
        private const val KEY_EMAIL = "session_email"
        private const val KEY_NOMBRE = "session_nombre"
        private const val KEY_ROL = "session_rol"
        private const val KEY_LOGIN_TIMESTAMP = "session_login_ts"
        private const val KEY_AES_128_B64 = "bt_aes128_key_b64"

        // Clave simétrica de 16 bytes (128 bits) compartida con el firmware Arduino / Nodo Vehículo.
        private const val DEFAULT_PROTOTYPE_AES_KEY = "INACAP_IOT_27400"
    }
}
