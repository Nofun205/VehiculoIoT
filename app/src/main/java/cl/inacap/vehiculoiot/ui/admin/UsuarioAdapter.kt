package cl.inacap.vehiculoiot.ui.admin

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import cl.inacap.vehiculoiot.R
import cl.inacap.vehiculoiot.databinding.ItemUsuarioBinding
import cl.inacap.vehiculoiot.model.Usuario

class UsuarioAdapter(
    private val currentAdminUid: String,
    private val isUserLocked: (String) -> Boolean,
    private val onToggleValidado: (Usuario, Boolean) -> Unit,
    private val onEditClick: (Usuario) -> Unit,
    private val onUnlockClick: (Usuario) -> Unit,
) : ListAdapter<Usuario, UsuarioAdapter.UsuarioViewHolder>(DiffCallback) {

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): UsuarioViewHolder {
        val binding = ItemUsuarioBinding.inflate(
            LayoutInflater.from(parent.context),
            parent,
            false
        )
        return UsuarioViewHolder(binding)
    }

    override fun onBindViewHolder(holder: UsuarioViewHolder, position: Int) {
        holder.bind(getItem(position))
    }

    inner class UsuarioViewHolder(
        private val binding: ItemUsuarioBinding
    ) : RecyclerView.ViewHolder(binding.root) {

        fun bind(usuario: Usuario) {
            val ctx = binding.root.context
            val isSelf = usuario.uid == currentAdminUid

            binding.tvUserName.text = usuario.nombre.ifBlank { "(Sin nombre)" }
            binding.tvUserEmail.text = usuario.email

            val isAdmin = usuario.rol.equals(Usuario.ROL_ADMIN, ignoreCase = true)
            binding.tvRoleBadge.text = if (isAdmin) "ADMIN" else "OPERADOR"
            binding.tvRoleBadge.setTextColor(
                ContextCompat.getColor(
                    ctx,
                    if (isAdmin) R.color.iot_primary else R.color.iot_secondary
                )
            )

            // Desconectar listener antes de sincronizar estado para evitar disparos en reciclado
            binding.switchValidado.setOnCheckedChangeListener(null)
            binding.switchValidado.isChecked = usuario.validado
            binding.switchValidado.isEnabled = !isSelf
            binding.switchValidado.text = when {
                isSelf -> ctx.getString(R.string.admin_self_protected)
                usuario.validado -> "Acceso aprobado"
                else -> "Acceso revocado / pendiente"
            }
            binding.switchValidado.setTextColor(
                ContextCompat.getColor(
                    ctx,
                    if (usuario.validado) R.color.status_ok else R.color.status_danger
                )
            )

            binding.switchValidado.setOnCheckedChangeListener { _, isChecked ->
                if (!isSelf && isChecked != usuario.validado) {
                    onToggleValidado(usuario, isChecked)
                }
            }

            binding.btnEditUser.setOnClickListener {
                onEditClick(usuario)
            }

            val locked = !isSelf && isUserLocked(usuario.email)
            binding.layoutLockoutRow.visibility = if (locked) View.VISIBLE else View.GONE
            binding.btnUnlockUser.setOnClickListener {
                onUnlockClick(usuario)
            }
        }
    }

    companion object {
        private val DiffCallback = object : DiffUtil.ItemCallback<Usuario>() {
            override fun areItemsTheSame(oldItem: Usuario, newItem: Usuario): Boolean =
                oldItem.uid == newItem.uid

            override fun areContentsTheSame(oldItem: Usuario, newItem: Usuario): Boolean =
                oldItem == newItem
        }
    }
}
