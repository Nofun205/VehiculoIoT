# VehiculoIoT — Control y Monitoreo Inalámbrico Seguro para Vehículo IoT

Proyecto académico desarrollado para la **Evaluación Sumativa de la Unidad 2** de la asignatura **Aplicaciones Móviles para IoT (TI3042 — INACAP)**.

La aplicación móvil Android (`cl.inacap.vehiculoiot`) permite **controlar y monitorear en tiempo real de forma inalámbrica y segura** un vehículo prototipo basado en **Arduino, módulo Bluetooth HC-05, puente H L298N (motores DC) y sensor ultrasónico de proximidad HC-SR04**.

La **misma APK** puede desplegarse en **2 dispositivos Android interconectados vía Bluetooth Clásico SPP o Wi-Fi TCP local (puerto 8888)** (uno como *Consola Operador* y otro como *Nodo Vehículo*, incluyendo pruebas **Celular físico ↔ Emulador Android Studio**) manteniendo **compatibilidad 100% a nivel de trama cifrada** con el firmware Arduino incluido en este repositorio.

---

## 1. Justificación de Herramientas y Estándares Android (2.1.1.3)

| Componente | Tecnología elegida | Justificación |
|---|---|---|
| **Plataforma y Lenguaje** | Android Studio + Kotlin + Gradle Kotlin DSL (`minSdk 24`) | Estándar oficial de desarrollo Android, tipado seguro, Kotlin Coroutines (`Dispatchers.IO`) para E/S Bluetooth sin bloquear el hilo UI. |
| **Interfaz (UI)** | XML Views + ViewBinding + Material Design 3 | Cumple estándares de diseño Android (Material 3) con acceso seguro a vistas, componentes accesibles y soporte tema claro/oscuro. |
| **Comunicación inalámbrica** | **Bluetooth Clásico SPP** (`UUID 00001101-...`) + respaldo **Wi-Fi TCP (`:8888`)** | Enlace punto a punto de baja latencia compatible con **HC-05** y entre 2 celulares Android, más transporte **Wi-Fi TCP** con el mismo cifrado AES-128/CRC-16 para demostraciones Celular ↔ Emulador. |
| **Autenticación y Base de Datos** | **Firebase Authentication + Cloud Firestore** | Autenticación cifrada sobre HTTPS/TLS, control de acceso por roles (RBAC), persistencia en la nube y consultas en tiempo real mediante `SnapshotListener`. |

---

## 2. Comparativa y Selección del Método de Comunicación Inalámbrica (2.1.2.5)

Para el control en tiempo real de un vehículo prototipo con Arduino + HC-05 se evaluaron tres tecnologías:

| Criterio | **Bluetooth Clásico SPP (Elegido)** | Wi-Fi (TCP/HTTP local) | MQTT (Broker sobre Wi-Fi) |
|---|---|---|---|
| **Distancia** | **10 – 15 m** (Clase 2, ideal para control visual directo de un vehículo prototipo en laboratorio/terreno corto). | 30 – 50 m (requiere router/AP o hotspot configurado). | Global vía Internet (requiere conectividad permanente y broker). |
| **Consumo de energía** | **Bajo – Moderado** (~30–40 mA en módulo HC-05), adecuado para operación con batería en el vehículo. | Alto (~120–250 mA en ESP8266/ESP32), reduce autonomía de batería. | Alto (mantiene pila Wi-Fi + TCP/TLS + keep-alive hacia broker). |
| **Estabilidad y Latencia** | **Alta estabilidad local y muy baja latencia (< 30 ms)** por enlace directo punto a punto sin depender de red externa; permite Heartbeat cada 400 ms y corte Fail-Safe en 1000 ms. | Media (sensible a congestión del AP/router y cambios de IP/DHCP). | Variable (depende de latencia de red externa y disponibilidad del broker). |
| **Compatibilidad hardware** | **Nativa** con Arduino Uno/Nano + HC-05 (UART 9600 bps) y entre 2 teléfonos Android (RFCOMM SPP). | Requiere hardware Wi-Fi dedicado (ESP32/ESP8266). | Requiere hardware Wi-Fi + servidor broker (Mosquitto/EMQX/Cloud). |

**Conclusión:** Se selecciona **Bluetooth Clásico SPP** para el enlace crítico de control/telemetría OT (baja latencia, sin dependencia de router, bajo consumo y compatibilidad directa con HC-05), complementado con **Cloud Firestore sobre HTTPS/TLS** para la persistencia y monitoreo histórico en la nube.

---

## 3. Diseño de UI, Flujo de Navegación y Wireframes (2.1.2.6)

### Flujo de navegación entre pantallas

```mermaid
flowchart TD
    A["LoginActivity (Launcher)<br/>Correo + Contraseña + Rol"] -->|Firebase Auth + Firestore usuarios/uid| B{"¿validado == true<br/>y rol coincide?"}
    B -->|No| C["Bloqueo de acceso<br/>SignOut + Alerta visual"]
    B -->|Sí: rol = admin| D["AdminActivity<br/>RecyclerView tiempo real + Switch + Editar + FAB (+)"]
    B -->|Sí: rol = operador| E["MainActivity<br/>Selector: Consola Operador / Nodo Vehículo<br/>+ Barra Bluetooth SPP + BottomNavigationView"]
    E --> F["MonitorFragment<br/>BT + Heartbeat 400ms + HC-SR04 + Alertas OT + Historial Firestore"]
    E --> G["ActuatorFragment<br/>Switch Motores + Modo + Slider PWM + D-Pad + Parada Emergencia"]
    F <-->|Mismo VehicleSharedViewModel<br/>Socket SPP no se corta| G
```

### Esquema de vistas principales (Wireframes)

```text
+---------------------------+   +---------------------------+   +---------------------------+
|      LoginActivity        |   |      AdminActivity        |   |  MainActivity (Operador)  |
|---------------------------|   |---------------------------|   |---------------------------|
| [ISO/IEC 27400 Badge]     |   | Panel Administración [Sal]|   | VehiculoIoT         [Sal] |
| Vehículo IoT - INACAP     |   | Usuarios: 2 | Val: 2      |   | [Consola] | [Nodo Vehíc.] |
|                           |   | +-----------------------+ |   | [ Conectar HC-05 / Nodo ] |
| [ Correo electrónico    ] |   | | Admin INACAP  [ADMIN] | |   |---------------------------|
| [ Contraseña       (ojo)] |   | | Tu sesión (protegida) | |   | (Monitor) | (Actuador)    |
| (o) Operador ( ) Admin    |   | +-----------------------+ |   | - Estado BT + HB 400ms    |
|                           |   | +-----------------------+ |   | - Barra HC-SR04 (<15 rojo)|
| [    INICIAR SESIÓN     ] |   | | Operador   [OPERADOR] | |   | - Telemetría PWM / Motor  |
| [Mensaje error si bloquea]|   | | [x] Aprobado [Editar] | |   | - Alertas OT / Fail-Safe  |
|                           |   | +-----------------------+ |   | - Historial Firestore     |
|                           |   |            (+ Operador)   |   |---------------------------|
+---------------------------+   +---------------------------+   |  [Monitor]  |  [Actuador] |
                                                                +---------------------------+
```

```text
+-----------------------------------+
|         ActuatorFragment          |
|-----------------------------------|
| Control Maestro OT                |
|  Habilitar Motores         [ ON ] |
|-----------------------------------|
| Modo de Conducción                |
|  (o) Asistido (Interbloqueo <15cm)|
|  ( ) Manual                       |
|-----------------------------------|
| Velocidad PWM       60% (PWM 153) |
|  [===========o---------]          |
|-----------------------------------|
| Panel Direccional (Press & Hold)  |
|            [ AVANZAR ]            |
|     [ IZQ ]  [ STOP ]  [ DER ]    |
|           [ RETROCEDER ]          |
|-----------------------------------|
|    [  PARADA DE EMERGENCIA  ]     |
+-----------------------------------+
```

---

## 4. Arquitectura del Código (2.1.3.8)

```text
app/src/main/java/cl/inacap/vehiculoiot/
├── LoginActivity.kt                     # Autenticación Firebase Auth + validación rol/estado en Firestore
├── AdminActivity.kt                     # Gestión en tiempo real de usuarios (aprobar/revocar, editar, crear)
├── MainActivity.kt                      # Contenedor Operador: selector de modo + permisos BT + BottomNavigation
├── bluetooth/
│   └── BluetoothSppRepository.kt        # Cliente SPP (Consola) y Servidor SPP (Nodo Vehículo) + Fail-Safe OT
├── model/
│   ├── Usuario.kt                       # Modelo Firestore colección "usuarios"
│   └── Telemetria.kt                    # Modelo Firestore colección "telemetria_sensores"
├── security/
│   ├── SecureSessionManager.kt          # Android Keystore (AES256-GCM) + EncryptedSharedPreferences
│   └── ProtocolFrame.kt                 # Cifrado AES-128-CBC + tramas [SEQ|CMD|VAL|CRC] + CRC-16 + anti-replay
└── ui/
    ├── VehicleSharedViewModel.kt        # ViewModel compartido (mantiene vivo el socket SPP entre fragmentos)
    ├── monitor/
    │   ├── MonitorFragment.kt           # Estado BT, Heartbeat 400 ms, HC-SR04, alertas OT e historial Firestore
    │   └── TelemetriaAdapter.kt         # RecyclerView en tiempo real de telemetria_sensores
    ├── actuator/
    │   └── ActuatorFragment.kt          # Switch maestro, modo Asistido/Manual, Slider PWM, D-Pad y Parada Emergencia
    └── admin/
        └── UsuarioAdapter.kt            # RecyclerView en tiempo real de usuarios con Switch de validación
```

---

## 5. Seguridad ISO/IEC 27400 e Industria OT (2.1.3.9 y 2.1.3.10)

### Medidas ISO/IEC 27400
- **Autenticación y Control de Acceso (RBAC):** Firebase Authentication (correo y contraseña sobre TLS) combinado con validación en Firestore (`usuarios/{uid}` verifica `validado == true` y coincidencia exacta de `rol`).
- **Resguardo seguro en el dispositivo:** [SecureSessionManager.kt](app/src/main/java/cl/inacap/vehiculoiot/security/SecureSessionManager.kt) utiliza **Android Keystore (`AES256_GCM`) + `EncryptedSharedPreferences`** para metadatos de sesión y clave simétrica AES-128 (cero credenciales en texto plano, `android:allowBackup="false"`).
- **Permisos granulares (API 24–37):** `BLUETOOTH`, `BLUETOOTH_ADMIN`, `ACCESS_FINE_LOCATION` (`maxSdkVersion="30"`), y `BLUETOOTH_CONNECT`, `BLUETOOTH_SCAN` (`neverForLocation`), `BLUETOOTH_ADVERTISE` en Android 12+ con solicitud en tiempo de ejecución.
- **Confidencialidad, Integridad y Anti-Replay en Bluetooth:**
  - Trama estructurada: `[SEQ|CMD|VAL|CRC]`
  - **Cifrado simétrico:** `AES-128-CBC` con IV aleatorio de 16 bytes por trama y codificación Base64.
  - **Integridad:** `CRC-16/CCITT-FALSE` (4 dígitos hexadecimales).
  - **Anti-Replay:** secuencia incremental `SEQ` validada estrictamente (`seq > lastAcceptedSeq`).
- **Reglas de Seguridad Cloud Firestore:** definidas y publicadas desde [firestore.rules](firestore.rules) con denegación por defecto, aislamiento de PII en `usuarios`, bloqueo de escalamiento de privilegios y bitácora inmutable en `telemetria_sensores`.

### Medidas de Industria OT (Fail-Safe)
- **Heartbeat periódico:** la Consola Operador envía una trama cifrada `HB` cada **400 ms**.
- **Watchdog Timeout (1000 ms):** si el receptor (Nodo Vehículo o Arduino) deja de recibir latidos por más de **1000 ms** (pérdida de Bluetooth, cierre de app o batería), fuerza `PWM = 0`, detiene motores, activa `failSafeActivado = true` y exige reinicio de sesión (`RST`).
- **Interbloqueo OT por proximidad:** en modo **Asistido**, si `distanciaCm < 15 cm`, bloquea comandos de avance (`FWD`) tanto en la Consola como en el Vehículo y registra la alerta OT en Firestore.
- **Control maestro y Parada de Emergencia:** switch *Habilitar Motores*, D-Pad *press-and-hold* (al soltar envía `STP`) y botón rojo **PARADA DE EMERGENCIA** (`EMG`).

---

## 6. Matriz de Pruebas de Funcionamiento y Correcciones (2.1.3.11)

| Caso de prueba | Resultado | Evidencia / Corrección aplicada |
|---|---|---|
| Compilación Gradle con Firebase BoM `35.2.0` y AGP `9.5.3` | **Aprobado** | Se detectó incompatibilidad de metadatos Kotlin (`2.4.0` vs `2.2.0` en `firebase-auth:25.0.0`); corregido declarando `org.jetbrains.kotlin.jvm` `2.4.21` (`apply false`). |
| Compatibilidad `Base64` en `minSdk = 24` | **Aprobado** | Se reemplazó `java.util.Base64` (API 26+) por `kotlin.io.encoding.Base64` compatible con API 24+ y JVM. |
| Cifrado AES-128-CBC, IV aleatorio, CRC-16 y Anti-Replay | **Aprobado (5/5 tests)** | Validado con JUnit en `ProtocolCryptoTest.kt` (`./gradlew :app:testDebugUnitTest`). |
| Login con rol correcto / rol incorrecto / cuenta revocada | **Aprobado** | Probado en emulador contra Firebase Auth + `usuarios/{uid}` y `firestore.rules` publicadas. |
| Panel Admin en tiempo real (`Switch` validado + edición + FAB `+`) | **Aprobado** | Uso de instancia secundaria de `FirebaseApp` al crear cuentas para no cerrar la sesión activa del administrador. |
| Comunicación Bluetooth SPP entre 2 dispositivos + Fail-Safe | **Listo para demo física** | Verificado compilación APK (`app-debug.apk`) con modo Cliente/Servidor SPP y firmware Arduino compatible. |

---

## 7. Base de Datos Cloud Firestore y Cuentas de Prueba

### Colecciones
- **`usuarios/{uid}`:** `email` (`String`), `nombre` (`String`), `rol` (`"admin"` | `"operador"`), `validado` (`Boolean`).
- **`telemetria_sensores/{autoId}`:** `timestamp` (`Timestamp`), `operadorUid` (`String`), `distanciaCm` (`Int`), `velocidadPwm` (`Int`), `estadoMotor` (`String`), `modoConduccion` (`"Asistido"` | `"Manual"`), `alertaOt` (`String`), `failSafeActivado` (`Boolean`).

### Cuentas de prueba

| Rol | Correo | Contraseña | Pantalla destino |
|---|---|---|---|
| **Administrador** | `admin@inacap.cl` | `Admin1234` | `AdminActivity` (gestión de usuarios en tiempo real) |
| **Operador** | `operador@inacap.cl` | `Oper1234` | `MainActivity` (Consola Operador / Nodo Vehículo) |

---

## 8. Compilación y Demostración en Clase (2.1.4)

```bash
./gradlew :app:assembleDebug :app:testDebugUnitTest
```
- APK generada en: `app/build/outputs/apk/debug/app-debug.apk`

### Demostración con 2 celulares Android (Bluetooth SPP)
1. Instalar `app-debug.apk` en ambos teléfonos y emparejarlos en *Ajustes → Bluetooth*.
2. **Teléfono 2:** iniciar sesión como Operador → elegir **Nodo Vehículo** → presionar **Servidor BT**.
3. **Teléfono 1:** iniciar sesión como Operador → elegir **Consola Operador** → presionar **BT SPP** y seleccionar el Teléfono 2.
4. En **Actuador**, activar *Habilitar Motores* y probar el D-Pad; en el Teléfono 2 bajar la distancia a `< 15 cm` para validar el **Interbloqueo OT**, o usar *Simular Pérdida Heartbeat* en el Teléfono 1 para validar el **Fail-Safe (> 1000 ms)**.

### Demostración Celular físico ↔ Emulador Android Studio (Wi-Fi TCP, puerto 8888)
Ideal cuando solo se dispone de un teléfono físico y el emulador de Android Studio en la misma red Wi-Fi (usa exactamente el mismo protocolo cifrado AES-128-CBC + CRC-16 + Anti-Replay + Heartbeat 400 ms / Watchdog 1000 ms):
1. Conectar el PC y el celular a la **misma red Wi-Fi**.
2. **En el Celular físico:** iniciar sesión como Operador → elegir **Nodo Vehículo** → presionar **Wi-Fi TCP** y anotar la IP que muestra en pantalla (ej. `192.168.1.25:8888`).
3. **En el Emulador:** iniciar sesión como Operador → dejar en **Consola Operador** → presionar **Wi-Fi TCP** → ingresar la IP del celular → **Conectar**.
4. Conducir desde el Emulador, simular obstáculo `< 15 cm` desde el Celular y verificar telemetría y alertas en vivo en Cloud Firestore.

### Hardware físico Arduino (opcional)
El firmware compatible sin librerías externas se encuentra en:
- [arduino/VehiculoIoT_Arduino/VehiculoIoT_Arduino.ino](arduino/VehiculoIoT_Arduino/VehiculoIoT_Arduino.ino)
- [arduino/VehiculoIoT_Arduino/Aes128Cbc.h](arduino/VehiculoIoT_Arduino/Aes128Cbc.h)
- Diagrama de pines completo en [arduino/VehiculoIoT_Arduino/README_CONEXIONES.md](arduino/VehiculoIoT_Arduino/README_CONEXIONES.md)
