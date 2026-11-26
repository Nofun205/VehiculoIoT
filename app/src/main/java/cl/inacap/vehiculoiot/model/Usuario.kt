package cl.inacap.vehiculoiot.model

import androidx.annotation.Keep

@Keep
data class Usuario(
    val uid: String = "",
    val email: String = "",
    val nombre: String = "",
    val rol: String = ROL_OPERADOR,
    val validado: Boolean = false
) {
    companion object {
        const val COLLECTION = "usuarios"
        const val FIELD_EMAIL = "email"
        const val FIELD_NOMBRE = "nombre"
        const val FIELD_ROL = "rol"
        const val FIELD_VALIDADO = "validado"

        const val ROL_ADMIN = "admin"
        const val ROL_OPERADOR = "operador"
    }
}
