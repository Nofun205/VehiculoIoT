package cl.inacap.vehiculoiot.model

import androidx.annotation.Keep
import com.google.firebase.Timestamp

@Keep
data class Telemetria(
    val id: String = "",
    val timestamp: Timestamp = Timestamp.now(),
    val operadorUid: String = "",
    val distanciaCm: Int = 0,
    val velocidadPwm: Int = 0,
    val estadoMotor: String = "DETENIDO",
    val modoConduccion: String = MODO_ASISTIDO,
    val alertaOt: String = ALERTA_OK,
    val failSafeActivado: Boolean = false
) {
    fun toFirestoreMap(): Map<String, Any> = mapOf(
        FIELD_TIMESTAMP to timestamp,
        FIELD_OPERADOR_UID to operadorUid,
        FIELD_DISTANCIA_CM to distanciaCm,
        FIELD_VELOCIDAD_PWM to velocidadPwm,
        FIELD_ESTADO_MOTOR to estadoMotor,
        FIELD_MODO_CONDUCCION to modoConduccion,
        FIELD_ALERTA_OT to alertaOt,
        FIELD_FAIL_SAFE to failSafeActivado
    )

    companion object {
        const val COLLECTION = "telemetria_sensores"
        const val FIELD_TIMESTAMP = "timestamp"
        const val FIELD_OPERADOR_UID = "operadorUid"
        const val FIELD_DISTANCIA_CM = "distanciaCm"
        const val FIELD_VELOCIDAD_PWM = "velocidadPwm"
        const val FIELD_ESTADO_MOTOR = "estadoMotor"
        const val FIELD_MODO_CONDUCCION = "modoConduccion"
        const val FIELD_ALERTA_OT = "alertaOt"
        const val FIELD_FAIL_SAFE = "failSafeActivado"

        const val MODO_ASISTIDO = "Asistido"
        const val MODO_MANUAL = "Manual"
        const val ALERTA_OK = "Nominal"
    }
}
