package cl.inacap.vehiculoiot

import android.content.Intent
import android.os.Bundle
import android.text.InputType
import android.util.Patterns
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.FrameLayout
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.lifecycleScope
import cl.inacap.vehiculoiot.databinding.ActivityLoginBinding
import cl.inacap.vehiculoiot.model.Usuario
import cl.inacap.vehiculoiot.security.LoginAttemptPolicy
import cl.inacap.vehiculoiot.security.LoginLockoutState
import cl.inacap.vehiculoiot.security.SecureSessionManager
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout
import com.google.firebase.Firebase
import com.google.firebase.FirebaseNetworkException
import com.google.firebase.FirebaseTooManyRequestsException
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.auth.FirebaseAuthInvalidCredentialsException
import com.google.firebase.auth.FirebaseAuthInvalidUserException
import com.google.firebase.auth.auth
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.firestore
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.tasks.await
import kotlin.time.Duration.Companion.seconds

class LoginActivity : AppCompatActivity() {

    private lateinit var binding: ActivityLoginBinding
    private lateinit var auth: FirebaseAuth
    private lateinit var firestore: FirebaseFirestore
    private lateinit var sessionManager: SecureSessionManager

    private var lockoutCountdownJob: Job? = null
    private var isShowingLockoutError: Boolean = false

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
        auth.setLanguageCode("es")
        firestore = Firebase.firestore
        sessionManager = SecureSessionManager(this)

        setupListeners()
        verificarSesionActiva()
    }

    private fun setupListeners() {
        binding.btnIniciarSesion.setOnClickListener {
            intentarLogin()
        }

        binding.btnRecuperarPassword.setOnClickListener {
            mostrarDialogoRecuperarPassword()
        }

        binding.etEmail.doAfterTextChanged { editable ->
            val typedEmail = editable?.toString()?.trim().orEmpty()
            if (typedEmail.isNotEmpty() && Patterns.EMAIL_ADDRESS.matcher(typedEmail).matches()) {
                val lockout = sessionManager.getLoginLockoutState(typedEmail)
                if (lockout.isLocked) {
                    iniciarContadorBloqueo(typedEmail, lockout)
                } else {
                    detenerContadorBloqueo(clearLockoutBanner = true)
                }
            } else {
                detenerContadorBloqueo(clearLockoutBanner = true)
            }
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
            setLoading(loading = true)
            clearMessages()
            try {
                val usuario = obtenerPerfilUsuario(currentUser.uid)
                if ((usuario == null) || !usuario.validado) {
                    cerrarSesionLocal()
                    if (usuario != null) {
                        showError(getString(R.string.error_cuenta_no_validada))
                    }
                    return@launch
                }
                sessionManager.resetFailedLoginAttempts(usuario.email)
                sessionManager.saveSession(usuario)
                redirigirSegunRol(usuario.rol)
            } catch (_: Exception) {
                // Si falla la red al revalidar, el usuario puede iniciar sesión manualmente.
            } finally {
                setLoading(loading = false)
            }
        }
    }

    private fun intentarLogin() {
        clearMessages()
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

        // Control ISO/IEC 27400: verificar si la cuenta ya está bloqueada tras 3 intentos fallidos
        val lockoutBefore = sessionManager.getLoginLockoutState(email)
        if (lockoutBefore.isLocked) {
            iniciarContadorBloqueo(email, lockoutBefore)
            return
        }

        lifecycleScope.launch {
            setLoading(loading = true)
            try {
                val authResult = auth.signInWithEmailAndPassword(email, password).await()
                val uid = authResult.user?.uid
                if (uid.isNullOrBlank()) {
                    cerrarSesionLocal()
                    manejarIntentoFallido(email)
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

                // Login válido: limpiar contador de intentos fallidos y guardar sesión segura
                detenerContadorBloqueo()
                sessionManager.resetFailedLoginAttempts(email)
                sessionManager.saveSession(usuario)
                redirigirSegunRol(usuario.rol)
            } catch (e: Exception) {
                cerrarSesionLocal()
                when (e) {
                    is FirebaseAuthInvalidUserException,
                    is FirebaseAuthInvalidCredentialsException,
                    -> manejarIntentoFallido(email)

                    is FirebaseTooManyRequestsException -> {
                        val lockedState = sessionManager.enforceAccountLockout(email)
                        iniciarContadorBloqueo(email, lockedState)
                    }

                    is FirebaseNetworkException -> showError(getString(R.string.error_sin_red))
                    else -> showError(
                        getString(R.string.error_auth_generico, e.localizedMessage ?: "Error desconocido"),
                    )
                }
            } finally {
                setLoading(loading = false)
            }
        }
    }

    private fun manejarIntentoFallido(email: String) {
        val state = sessionManager.recordFailedLoginAttempt(email)
        if (state.isLocked) {
            iniciarContadorBloqueo(email, state)
        } else {
            val mensaje = if (state.remainingAttempts == 1) {
                getString(R.string.error_credenciales_ultimo_intento)
            } else {
                getString(
                    R.string.error_credenciales_intentos,
                    state.remainingAttempts,
                    LoginAttemptPolicy.MAX_FAILED_ATTEMPTS,
                )
            }
            showError(mensaje)
        }
    }

    private fun iniciarContadorBloqueo(email: String, initialState: LoginLockoutState) {
        detenerContadorBloqueo()
        isShowingLockoutError = true
        mostrarMensajeBloqueo(initialState.remainingLockMs)

        lockoutCountdownJob = lifecycleScope.launch {
            while (isActive) {
                delay(1.seconds)
                val current = sessionManager.getLoginLockoutState(email)
                if (!current.isLocked) {
                    isShowingLockoutError = false
                    clearError()
                    break
                }
                mostrarMensajeBloqueo(current.remainingLockMs)
            }
        }
    }

    private fun mostrarMensajeBloqueo(remainingLockMs: Long) {
        val tiempoRestante = LoginAttemptPolicy.formatRemainingTime(remainingLockMs)
        showError(
            getString(
                R.string.error_cuenta_bloqueada_intentos,
                LoginAttemptPolicy.MAX_FAILED_ATTEMPTS,
                tiempoRestante,
            ),
        )
    }

    private fun detenerContadorBloqueo(clearLockoutBanner: Boolean = false) {
        lockoutCountdownJob?.cancel()
        lockoutCountdownJob = null
        if (clearLockoutBanner && isShowingLockoutError) {
            isShowingLockoutError = false
            clearError()
        }
    }

    private fun mostrarDialogoRecuperarPassword() {
        val tilEmail = TextInputLayout(
            this,
            null,
            com.google.android.material.R.attr.textInputOutlinedStyle,
        ).apply {
            hint = getString(R.string.login_email_hint)
        }
        val etResetEmail = TextInputEditText(tilEmail.context).apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS
            maxLines = 1
            setText(binding.etEmail.text?.toString()?.trim().orEmpty())
        }
        tilEmail.addView(etResetEmail)

        val paddingPx = (20 * resources.displayMetrics.density).toInt()
        val container = FrameLayout(this).apply {
            setPadding(paddingPx, paddingPx / 2, paddingPx, 0)
            addView(tilEmail)
        }

        val dialog = MaterialAlertDialogBuilder(this)
            .setTitle(R.string.reset_password_dialog_title)
            .setMessage(R.string.reset_password_dialog_message)
            .setView(container)
            .setNegativeButton(R.string.admin_btn_cancelar, null)
            .setPositiveButton(R.string.reset_password_btn_send, null)
            .create()

        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                tilEmail.error = null
                val resetEmail = etResetEmail.text?.toString()?.trim().orEmpty()
                if (resetEmail.isEmpty() || !Patterns.EMAIL_ADDRESS.matcher(resetEmail).matches()) {
                    tilEmail.error = getString(R.string.error_email_invalido)
                    return@setOnClickListener
                }
                dialog.dismiss()
                enviarCorreoRecuperacion(resetEmail)
            }
        }
        dialog.show()
    }

    private fun enviarCorreoRecuperacion(email: String) {
        clearMessages()
        lifecycleScope.launch {
            setLoading(loading = true)
            try {
                auth.sendPasswordResetEmail(email).await()
                showInfo(getString(R.string.reset_password_sent, email))
            } catch (e: Exception) {
                val mensaje = when (e) {
                    is FirebaseNetworkException -> getString(R.string.error_sin_red)
                    is FirebaseTooManyRequestsException -> getString(R.string.reset_password_too_many)
                    else -> getString(
                        R.string.reset_password_error,
                        e.localizedMessage ?: "Error desconocido",
                    )
                }
                showError(mensaje)
            } finally {
                setLoading(loading = false)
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
        binding.btnRecuperarPassword.isEnabled = !loading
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

    private fun showInfo(message: String) {
        binding.tvInfo.text = message
        binding.tvInfo.visibility = View.VISIBLE
    }

    private fun clearMessages() {
        clearError()
        binding.tvInfo.text = ""
        binding.tvInfo.visibility = View.GONE
    }

    override fun onDestroy() {
        detenerContadorBloqueo()
        super.onDestroy()
    }
}
