package cl.inacap.vehiculoiot

import android.content.Intent
import android.os.Bundle
import android.util.Patterns
import android.view.View
import android.view.inputmethod.EditorInfo
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.lifecycleScope
import cl.inacap.vehiculoiot.databinding.ActivityLoginBinding
import cl.inacap.vehiculoiot.model.Usuario
import cl.inacap.vehiculoiot.security.SecureSessionManager
import com.google.firebase.Firebase
import com.google.firebase.FirebaseNetworkException
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.auth.FirebaseAuthInvalidCredentialsException
import com.google.firebase.auth.FirebaseAuthInvalidUserException
import com.google.firebase.auth.auth
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.firestore
import kotlinx.coroutines.launch
import kotlinx.coroutines.tasks.await

class LoginActivity : AppCompatActivity() {

    private lateinit var binding: ActivityLoginBinding
    private lateinit var auth: FirebaseAuth
    private lateinit var firestore: FirebaseFirestore
    private lateinit var sessionManager: SecureSessionManager

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        binding = ActivityLoginBinding.inflate(layoutInflater)
        setContentView(binding.root)

        ViewCompat.setOnApplyWindowInsetsListener(binding.loginRoot) { view, insets ->
            val systemBars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            view.setPadding(systemBars.left, systemBars.top, systemBars.right, systemBars.bottom)
            insets
        }

        auth = Firebase.auth
        firestore = Firebase.firestore
        sessionManager = SecureSessionManager(this)

        setupListeners()
        verificarSesionActiva()
    }

    private fun setupListeners() {
        binding.btnIniciarSesion.setOnClickListener {
            intentarLogin()
        }

        binding.etPassword.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_DONE) {
                intentarLogin()
                true
            } else {
                false
            }
        }
    }

    /**
     * Si ya existe una sesión de Firebase Auth, revalida contra Firestore
     * para asegurar que el administrador no haya revocado 'validado' ni cambiado el rol.
     */
    private fun verificarSesionActiva() {
        val currentUser = auth.currentUser ?: return
        lifecycleScope.launch {
            setLoading(true)
            clearError()
            try {
                val usuario = obtenerPerfilUsuario(currentUser.uid)
                if (usuario == null || !usuario.validado) {
                    cerrarSesionLocal()
                    if (usuario != null) {
                        showError(getString(R.string.error_cuenta_no_validada))
                    }
                    return@launch
                }
                sessionManager.saveSession(usuario)
                redirigirSegunRol(usuario.rol)
            } catch (_: Exception) {
                // Si falla la red al revalidar, el usuario puede iniciar sesión manualmente.
            } finally {
                setLoading(false)
            }
        }
    }

    private fun intentarLogin() {
        clearError()
        binding.tilEmail.error = null
        binding.tilPassword.error = null

        val email = binding.etEmail.text?.toString()?.trim().orEmpty()
        val password = binding.etPassword.text?.toString().orEmpty()
        val rolSeleccionado = if (binding.rbAdmin.isChecked) {
            Usuario.ROL_ADMIN
        } else {
            Usuario.ROL_OPERADOR
        }

        var esValido = true
        if (email.isEmpty() || !Patterns.EMAIL_ADDRESS.matcher(email).matches()) {
            binding.tilEmail.error = getString(R.string.error_email_invalido)
            esValido = false
        }
        if (password.length < 6) {
            binding.tilPassword.error = getString(R.string.error_password_corta)
            esValido = false
        }
        if (!esValido) return

        lifecycleScope.launch {
            setLoading(true)
            try {
                val authResult = auth.signInWithEmailAndPassword(email, password).await()
                val uid = authResult.user?.uid
                if (uid.isNullOrBlank()) {
                    cerrarSesionLocal()
                    showError(getString(R.string.error_credenciales))
                    return@launch
                }

                val usuario = obtenerPerfilUsuario(uid)
                if (usuario == null) {
                    cerrarSesionLocal()
                    showError(getString(R.string.error_perfil_no_encontrado))
                    return@launch
                }

                if (!usuario.validado) {
                    cerrarSesionLocal()
                    showError(getString(R.string.error_cuenta_no_validada))
                    return@launch
                }

                if (!usuario.rol.equals(rolSeleccionado, ignoreCase = true)) {
                    cerrarSesionLocal()
                    val etiquetaRol = if (rolSeleccionado == Usuario.ROL_ADMIN) {
                        getString(R.string.role_admin)
                    } else {
                        getString(R.string.role_operador)
                    }
                    showError(getString(R.string.error_rol_no_coincide, etiquetaRol))
                    return@launch
                }

                sessionManager.saveSession(usuario)
                redirigirSegunRol(usuario.rol)
            } catch (e: Exception) {
                cerrarSesionLocal()
                val mensaje = when (e) {
                    is FirebaseAuthInvalidUserException,
                    is FirebaseAuthInvalidCredentialsException -> getString(R.string.error_credenciales)
                    is FirebaseNetworkException -> getString(R.string.error_sin_red)
                    else -> getString(R.string.error_auth_generico, e.localizedMessage ?: "Error desconocido")
                }
                showError(mensaje)
            } finally {
                setLoading(false)
            }
        }
    }

    private suspend fun obtenerPerfilUsuario(uid: String): Usuario? {
        val snapshot = firestore
            .collection(Usuario.COLLECTION)
            .document(uid)
            .get()
            .await()

        if (!snapshot.exists()) return null

        val parsed = snapshot.toObject(Usuario::class.java) ?: return null
        return parsed.copy(uid = snapshot.id)
    }

    private fun redirigirSegunRol(rol: String) {
        val destination = if (rol.equals(Usuario.ROL_ADMIN, ignoreCase = true)) {
            AdminActivity::class.java
        } else {
            MainActivity::class.java
        }
        val intent = Intent(this, destination).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK
        }
        startActivity(intent)
        finish()
    }

    private fun cerrarSesionLocal() {
        auth.signOut()
        sessionManager.clearSession()
    }

    private fun setLoading(loading: Boolean) {
        binding.progressLogin.visibility = if (loading) View.VISIBLE else View.GONE
        binding.btnIniciarSesion.isEnabled = !loading
        binding.etEmail.isEnabled = !loading
        binding.etPassword.isEnabled = !loading
        binding.rbOperador.isEnabled = !loading
        binding.rbAdmin.isEnabled = !loading
    }

    private fun showError(message: String) {
        binding.tvError.text = message
        binding.tvError.visibility = View.VISIBLE
    }

    private fun clearError() {
        binding.tvError.text = ""
        binding.tvError.visibility = View.GONE
    }
}
