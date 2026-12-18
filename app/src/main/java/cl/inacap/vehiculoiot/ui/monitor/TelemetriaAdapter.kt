package cl.inacap.vehiculoiot.ui.monitor

import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import cl.inacap.vehiculoiot.R
import cl.inacap.vehiculoiot.databinding.ItemTelemetriaBinding
import cl.inacap.vehiculoiot.model.Telemetria
import java.text.SimpleDateFormat
import java.util.Locale

class TelemetriaAdapter :
    ListAdapter<Telemetria, TelemetriaAdapter.TelemetriaViewHolder>(DiffCallback) {

    private val timeFormat = SimpleDateFormat("HH:mm:ss", Locale.getDefault())

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): TelemetriaViewHolder {
        val binding = ItemTelemetriaBinding.inflate(
            LayoutInflater.from(parent.context),
            parent,
            false
        )
        return TelemetriaViewHolder(binding)
    }

    override fun onBindViewHolder(holder: TelemetriaViewHolder, position: Int) {
        holder.bind(getItem(position))
    }

    inner class TelemetriaViewHolder(
        private val binding: ItemTelemetriaBinding
    ) : RecyclerView.ViewHolder(binding.root) {

        fun bind(item: Telemetria) {
            val ctx = binding.root.context
            binding.tvItemSummary.text = ctx.getString(
                R.string.telemetry_item_summary,
                item.distanciaCm,
                item.velocidadPwm,
                item.estadoMotor
            )
            binding.tvItemTime.text = timeFormat.format(item.timestamp.toDate())

            val failSafeTag = if (item.failSafeActivado) " • FAIL-SAFE" else ""
            binding.tvItemDetail.text = ctx.getString(
                R.string.telemetry_item_detail,
                item.modoConduccion,
                item.alertaOt,
                failSafeTag
            )

            val hasAlert = item.failSafeActivado ||
                item.distanciaCm <= cl.inacap.vehiculoiot.bluetooth.BluetoothSppRepository.OT_INTERLOCK_DISTANCE_CM ||
                !item.alertaOt.equals(Telemetria.ALERTA_OK, ignoreCase = true)

            val summaryColor = if (hasAlert) {
                ContextCompat.getColor(ctx, R.color.status_danger)
            } else {
                ContextCompat.getColor(ctx, R.color.status_ok)
            }
            binding.tvItemSummary.setTextColor(summaryColor)
        }
    }

    companion object {
        private val DiffCallback = object : DiffUtil.ItemCallback<Telemetria>() {
            override fun areItemsTheSame(oldItem: Telemetria, newItem: Telemetria): Boolean =
                oldItem.id == newItem.id

            override fun areContentsTheSame(oldItem: Telemetria, newItem: Telemetria): Boolean =
                oldItem == newItem
        }
    }
}
