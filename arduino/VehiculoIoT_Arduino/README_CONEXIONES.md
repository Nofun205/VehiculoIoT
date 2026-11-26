# VehiculoIoT — Guía de Hardware Arduino + Demostración en Clase

## 1. Conexión de Pines (Arduino Uno / Nano)

| Módulo | Pin del módulo | Pin Arduino | Notas |
|---|---|---|---|
| **Bluetooth HC-05** | `VCC` | `5V` | Alimentación |
| **Bluetooth HC-05** | `GND` | `GND` | Tierra común |
| **Bluetooth HC-05** | `TXD` | `D2` (`PIN_BT_RX`) | Datos HC-05 → Arduino |
| **Bluetooth HC-05** | `RXD` | `D3` (`PIN_BT_TX`) | Usar divisor resistivo (1 kΩ + 2 kΩ) para bajar 5V a 3.3V |
| **Puente H L298N** | `ENA` | `D5` (PWM) | Velocidad motor izquierdo (`0..255`) |
| **Puente H L298N** | `IN1` / `IN2` | `D6` / `D7` | Dirección motor izquierdo |
| **Puente H L298N** | `IN3` / `IN4` | `D8` / `D9` | Dirección motor derecho |
| **Puente H L298N** | `ENB` | `D10` (PWM) | Velocidad motor derecho (`0..255`) |
| **Puente H L298N** | `GND` | `GND` | Compartir GND con Arduino y batería de motores |
| **Sensor HC-SR04** | `VCC` / `GND` | `5V` / `GND` | Alimentación |
| **Sensor HC-SR04** | `TRIG` | `D11` | Disparo ultrasónico |
| **Sensor HC-SR04** | `ECHO` | `D12` | Lectura de eco |

## 2. Cómo cargar el firmware en Arduino IDE
1. Abre `arduino/VehiculoIoT_Arduino/VehiculoIoT_Arduino.ino` en **Arduino IDE**.
2. Verifica que `Aes128Cbc.h` esté en la misma carpeta (se carga automáticamente en una pestaña; **no requiere instalar librerías externas**).
3. Selecciona tu placa (`Arduino Uno` o `Arduino Nano`) y puerto COM, y presiona **Subir**.
4. Empareja el módulo **HC-05** en tu teléfono Android (PIN por defecto: `1234` o `0000`).

## 3. Cómo generar la APK para instalar en 2 celulares Android
En Android Studio:
1. Menú **Build → Generate App Bundles or APKs → Generate APKs** (o `./gradlew :app:assembleDebug`).
2. La APK quedará en `app/build/outputs/apk/debug/app-debug.apk`.
3. Instala esa misma APK en ambos teléfonos Android para demostrar:
   - **Teléfono 1:** Login como `operador@inacap.cl` → **Consola Operador** → Conectar al Teléfono 2 (o al HC-05).
   - **Teléfono 2:** Login como `operador@inacap.cl` → **Nodo Vehículo** → **Iniciar Servidor SPP** (simula Arduino/HC-05 + HC-SR04 + Fail-Safe 1000 ms).
   - **Rol Admin:** Login como `admin@inacap.cl` → Panel en tiempo real para aprobar/revocar operadores y crear nuevas cuentas.
