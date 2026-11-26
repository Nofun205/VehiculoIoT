package cl.inacap.vehiculoiot

import android.content.Intent
import android.os.Bundle
import android.util.Patterns
import android.view.View
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import cl.inacap.vehiculoiot.databinding.ActivityAdminBinding
import cl.inacap.vehiculoiot.databinding.DialogUsuarioBinding
import cl.inacap.vehiculoiot.model.Usuario
import cl.inacap.vehiculoiot.security.SecureSessionManager
import cl.inacap.vehiculoiot.ui.admin.UsuarioAdapter
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.snackbar.Snackbar
import com.google.firebase.Firebase
import com.google.firebase.FirebaseApp
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.auth.FirebaseAuthUserCollisionException
import com.google.firebase.auth.auth
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.ListenerRegistration
import com.google.firebase.firestore.firestore
import kotlinx.coroutines.launch
import kotlinx.coroutines.tasks.await

class AdminActivity : AppCompatActivity() {

    private lateinit var binding: ActivityAdminBinding
    private lateinit var auth: FirebaseAuth
    private lateinit var firestore: FirebaseFirestore
    private lateinit var sessionManager: SecureSessionManager
    private lateinit var usuarioAdapter: UsuarioAdapter

    private var usersListener: ListenerRegistration? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        binding = ActivityAdminBinding.inflate(layoutInflater)
        setContentView(binding.root)

        ViewCompat.setOnApplyWindowInsetsListener(binding.adminRoot) { view, insets ->
            val systemBars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            view.setPadding(systemBars.left, systemBars.top, systemBars.right, systemBars.bottom)
            insets
        }

        auth = Firebase.auth
        firestore = Firebase.firestore
        sessionManager = SecureSessionManager(this)

        setupToolbar()
        setupRecyclerView()
        setupFab()
        startUsersRealtimeListener()
    }

    private fun setupToolbar() {
        val nombre = sessionManager.getNombre().orEmpty().ifBlank { "Administrador" }
        val email = sessionManager.getEmail().orEmpty()
        binding.topAppBarAdmin.subtitle = if (email.isNotBlank()) "$nombre ($email)" else nombre

        binding.btnCerrarSesion.setOnClickListener {
            usersListener?.remove()
            auth.signOut()
            sessionManager.clearSession()
            val intent = Intent(this, LoginActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK
            }
            startActivity(intent)
            finish()
        }
    }

    private fun setupRecyclerView() {
        val currentAdminUid = auth.currentUser?.uid ?: sessionManager.getUid().orEmpty()
        usuarioAdapter = UsuarioAdapter(
            currentAdminUid = currentAdminUid,
            onToggleValidado = { usuario, nuevoEstado ->
                actualizarValidado(usuario, nuevoEstado)
            },
            onEditClick = { usuario ->
                mostrarDialogoUsuario(usuarioExistente = usuario)
            }
        )

        binding.rvUsuarios.apply {
            layoutManager = LinearLayoutManager(this@AdminActivity)
            adapter = usuarioAdapter
        }
    }

    private fun setupFab() {
        binding.fabAddUser.setOnClickListener {
            mostrarDialogoUsuario(usuarioExistente = null)
        }
    }

    private fun startUsersRealtimeListener() {
        setLoading(true)
        usersListener?.remove()
        usersListener = firestore.collection(Usuario.COLLECTION)
            .addSnapshotListener { snapshots, error ->
                setLoading(false)
                if (error != null) {
                    showSnackbar("Error al leer usuarios: ${error.localizedMessage ?: "sin permisos"}")
                    return@addSnapshotListener
                }
                if (snapshots == null) return@addSnapshotListener

                val usuarios = snapshots.documents.mapNotNull { doc ->
                    doc.toObject(Usuario::class.java)?.copy(uid = doc.id)
                }.sortedWith(
                    compareBy<Usuario> { it.rol != Usuario.ROL_ADMIN }.thenBy { it.nombre.lowercase() }
                )

                usuarioAdapter.submitList(usuarios)
                binding.tvEmptyUsers.visibility = if (usuarios.isEmpty()) View.VISIBLE else View.GONE

                val total = usuarios.size
                val validados = usuarios.count { it.validado }
                val pendientes = total - validados
                binding.tvAdminStats.text =
                    "Usuarios: $total • Validados: $validados • Pendientes/Revocados: $pendientes"
            }
    }

    private fun actualizarValidado(usuario: Usuario, validado: Boolean) {
        lifecycleScope.launch {
            setLoading(true)
            try {
                firestore.collection(Usuario.COLLECTION)
                    .document(usuario.uid)
                    .update(Usuario.FIELD_VALIDADO, validado)
                    .await()

                val accion = if (validado) "aprobado" else "revocado"
                showSnackbar("Acceso $accion para ${usuario.email}")
            } catch (e: Exception) {
                showSnackbar("Error al actualizar acceso: ${e.localizedMessage ?: "error"}")
            } finally {
                setLoading(false)
            }
        }
    }

    private fun mostrarDialogoUsuario(usuarioExistente: Usuario?) {
        val isEditing = usuarioExistente != null
        val isSelf = usuarioExistente?.uid == (auth.currentUser?.uid ?: sessionManager.getUid())
        val dialogBinding = DialogUsuarioBinding.inflate(layoutInflater)

        if (isEditing) {
            dialogBinding.etDialogNombre.setText(usuarioExistente.nombre)
            dialogBinding.etDialogEmail.setText(usuarioExistente.email)
            dialogBinding.etDialogEmail.isEnabled = false
            dialogBinding.tilDialogPassword.visibility = View.GONE

            if (usuarioExistente.rol.equals(Usuario.ROL_ADMIN, ignoreCase = true)) {
                dialogBinding.rbDialogAdmin.isChecked = true
            } else {
                dialogBinding.rbDialogOperador.isChecked = true
            }
            dialogBinding.switchDialogValidado.isChecked = usuarioExistente.validado

            if (isSelf) {
                dialogBinding.rbDialogOperador.isEnabled = false
                dialogBinding.rbDialogAdmin.isEnabled = false
                dialogBinding.switchDialogValidado.isEnabled = false
            }
        }

        val dialog = MaterialAlertDialogBuilder(this)
            .setTitle(
                if (isEditing) R.string.admin_dialog_edit_title else R.string.admin_dialog_create_title
            )
            .setView(dialogBinding.root)
            .setNegativeButton(R.string.admin_btn_cancelar, null)
            .setPositiveButton(
                if (isEditing) R.string.admin_btn_guardar else R.string.admin_btn_crear,
                null
            )
            .create()

        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                dialogBinding.tilDialogNombre.error = null
                dialogBinding.tilDialogEmail.error = null
                dialogBinding.tilDialogPassword.error = null

                val nombre = dialogBinding.etDialogNombre.text?.toString()?.trim().orEmpty()
                val email = dialogBinding.etDialogEmail.text?.toString()?.trim().orEmpty()
                val password = dialogBinding.etDialogPassword.text?.toString().orEmpty()
                val rol = if (dialogBinding.rbDialogAdmin.isChecked) {
                    Usuario.ROL_ADMIN
                } else {
                    Usuario.ROL_OPERADOR
                }
                val validado = dialogBinding.switchDialogValidado.isChecked

                var ok = true
                if (nombre.isBlank()) {
                    dialogBinding.tilDialogNombre.error = getString(R.string.admin_error_nombre)
                    ok = false
                }
                if (!isEditing) {
                    if (email.isBlank() || !Patterns.EMAIL_ADDRESS.matcher(email).matches()) {
                        dialogBinding.tilDialogEmail.error = getString(R.string.error_email_invalido)
                        ok = false
                    }
                    if (password.length < 6) {
                        dialogBinding.tilDialogPassword.error = getString(R.string.error_password_corta)
                        ok = false
                    }
                }
                if (!ok) return@setOnClickListener

                dialog.dismiss()
                if (isEditing) {
                    guardarEdicionUsuario(usuarioExistente.uid, nombre, rol, validado)
                } else {
                    crearNuevoUsuario(nombre, email, password, rol, validado)
                }
            }
        }
        dialog.show()
    }

    private fun guardarEdicionUsuario(
        uid: String,
        nombre: String,
        rol: String,
        validado: Boolean
    ) {
        lifecycleScope.launch {
            setLoading(true)
            try {
                val updates = mapOf(
                    Usuario.FIELD_NOMBRE to nombre,
                    Usuario.FIELD_ROL to rol,
                    Usuario.FIELD_VALIDADO to validado
                )
                firestore.collection(Usuario.COLLECTION)
                    .document(uid)
                    .update(updates)
                    .await()

                showSnackbar("Usuario actualizado correctamente.")
            } catch (e: Exception) {
                showSnackbar("Error al guardar cambios: ${e.localizedMessage ?: "error"}")
            } finally {
                setLoading(false)
            }
        }
    }

    /**
     * Crea la cuenta en Firebase Auth usando una instancia secundaria de FirebaseApp
     * para NO cerrar la sesión actual del Administrador, y luego registra su perfil en Firestore.
     */
    private fun crearNuevoUsuario(
        nombre: String,
        email: String,
        password: String,
        rol: String,
        validado: Boolean
    ) {
        lifecycleScope.launch {
            setLoading(true)
            try {
                val secondaryAuth = obtenerSecondaryAuth()
                val result = secondaryAuth
                    .createUserWithEmailAndPassword(email, password)
                    .await()
                val newUid = result.user?.uid
                secondaryAuth.signOut()

                if (newUid.isNullOrBlank()) {
                    showSnackbar("No se pudo obtener el UID del nuevo usuario.")
                    return@launch
                }

                val data = mapOf(
                    Usuario.FIELD_EMAIL to email,
                    Usuario.FIELD_NOMBRE to nombre,
                    Usuario.FIELD_ROL to rol,
                    Usuario.FIELD_VALIDADO to validado
                )
                firestore.collection(Usuario.COLLECTION)
                    .document(newUid)
                    .set(data)
                    .await()

                showSnackbar("Cuenta creada: $email ($rol)")
            } catch (e: Exception) {
                val msg = when (e) {
                    is FirebaseAuthUserCollisionException -> "Ya existe una cuenta con ese correo."
                    else -> "Error al crear usuario: ${e.localizedMessage ?: "error"}"
                }
                showSnackbar(msg)
            } finally {
                setLoading(false)
            }
        }
    }

    private fun obtenerSecondaryAuth(): FirebaseAuth {
        val existing = FirebaseApp.getApps(this).firstOrNull { it.name == SECONDARY_APP_NAME }
        val secondaryApp = existing ?: FirebaseApp.initializeApp(
            this,
            FirebaseApp.getInstance().options,
            SECONDARY_APP_NAME
        )
        return FirebaseAuth.getInstance(secondaryApp)
    }

    private fun setLoading(loading: Boolean) {
        binding.progressAdmin.visibility = if (loading) View.VISIBLE else View.GONE
    }

    private fun showSnackbar(message: String) {
        Snackbar.make(binding.root, message, Snackbar.LENGTH_SHORT).show()
    }

    override fun onDestroy() {
        usersListener?.remove()
        super.onDestroy()
    }

    companion object {
        private const val SECONDARY_APP_NAME = "VehiculoIoTAdminCreator"
    }
}
