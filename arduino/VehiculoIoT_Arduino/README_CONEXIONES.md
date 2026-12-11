# VehiculoIoT — Guía de Hardware Arduino + Demostración en Clase

## 1. Conexión de Pines (Hardware del Vehículo)

| Módulo | Pin del módulo | Pin Arduino | Notas |
|---|---|---|---|
| **Bluetooth HC-05** | `VCC` / `GND` | `5V` / `GND` | Alimentación |
| **Bluetooth HC-05** | `TXD` | `D13` (`PIN_BT_RX`) | Datos HC-05 → Arduino |
| **Bluetooth HC-05** | `RXD` | `D12` (`PIN_BT_TX`) | Usar divisor resistivo (1 kΩ + 2 kΩ) recomendado |
| **Motor 1 (28BYJ-48 + ULN2003)** | `IN1` / `IN2` / `IN3` / `IN4` | `D2` / `D3` / `D4` / `D5` | `Stepper(2048, 2, 4, 3, 5)` |
| **Motor 2 (28BYJ-48 + ULN2003)** | `IN1` / `IN2` / `IN3` / `IN4` | `A0` / `A1` / `A2` / `A3` | `Stepper(2048, A0, A2, A1, A3)` |
| **Sensor Ultrasónico HC-SR04** | `VCC` / `GND` | `5V` / `GND` | Alimentación `5V` |
| **Sensor Ultrasónico HC-SR04** | `TRIG` | `D6` (`PIN_TRIG`) | Pulso de disparo (`OUTPUT`) |
| **Sensor Ultrasónico HC-SR04** | `ECHO` | `D7` (`PIN_ECHO`) | Pulso de eco (`INPUT`) |
| **LCD 1602A I2C** | `SCL` / `SDA` | `D8` / `D9` | I2C por software, dirección `0x27` |
| **Buzzer** | `+` / `-` | `D10` / `GND` | Alerta acústica de proximidad y Fail-Safe |

## 2. Cómo cargar el firmware en Arduino IDE
1. Abre `arduino/VehiculoIoT_Arduino/VehiculoIoT_Arduino.ino` en **Arduino IDE**.
2. Verifica que `Aes128Cbc.h` esté en la misma carpeta (se carga automáticamente en una segunda pestaña; **no requiere instalar librerías externas**, usa `SoftwareSerial` y `Stepper` integradas).
3. Selecciona tu placa (`Arduino Uno` o `Arduino Nano`) y puerto COM, y presiona **Subir**.
4. Empareja el módulo **HC-05** en tu teléfono Android (PIN por defecto: `1234` o `0000`).

## 3. Cómo generar la APK para instalar en 2 celulares Android
En Android Studio:
1. Menú **Build → Generate App Bundles or APKs → Generate APKs** (o `./gradlew :app:assembleDebug`).
2. La APK quedará en `app/build/outputs/apk/debug/app-debug.apk`.
3. Instala esa misma APK en ambos teléfonos Android para demostrar:
   - **Teléfono 1:** Login como `operador@inacap.cl` → **Consola Operador** → Conectar al Teléfono 2 (o al HC-05).
   - **Teléfono 2:** Login como `operador@inacap.cl` → **Nodo Vehículo** → **Iniciar Servidor SPP** (simula Arduino/HC-05 + sensor ultrasónico + Fail-Safe 1000 ms).
   - **Rol Admin:** Login como `admin@inacap.cl` → Panel en tiempo real para aprobar/revocar operadores y crear nuevas cuentas.
