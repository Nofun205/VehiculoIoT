# VehiculoIoT — Guía de Hardware Arduino + Protocolo Seguro

## 1. Conexión de Pines (Hardware del Vehículo)

| Módulo | Pin del módulo | Pin Arduino | Notas |
|---|---|---|---|
| **Bluetooth HC-05** | `VCC` / `GND` | `5V` / `GND` | Alimentación |
| **Bluetooth HC-05** | `TXD` | `D13` (`PIN_BT_RX`) | Datos HC-05 → Arduino (`9600` bps) |
| **Bluetooth HC-05** | `RXD` | `D12` (`PIN_BT_TX`) | Usar divisor resistivo (1 kΩ + 2 kΩ) recomendado |
| **Motor 1 (28BYJ-48 + ULN2003)** | `IN1` / `IN2` / `IN3` / `IN4` | `D2` / `D3` / `D4` / `D5` | Control no bloqueante full-step |
| **Motor 2 (28BYJ-48 + ULN2003)** | `IN1` / `IN2` / `IN3` / `IN4` | `A0` / `A1` / `A2` / `A3` | Control no bloqueante full-step |
| **Sensor Ultrasónico HC-SR04** | `VCC` / `GND` | `5V` / `GND` | Alimentación `5V` |
| **Sensor Ultrasónico HC-SR04** | `TRIG` | `D6` (`PIN_TRIG`) | Pulso de disparo (`OUTPUT`) |
| **Sensor Ultrasónico HC-SR04** | `ECHO` | `D7` (`PIN_ECHO`) | Pulso de eco (`INPUT`) |
| **LCD 1602A I2C** | `SCL` / `SDA` | `D8` / `D9` | I2C por software, dirección `0x27` |
| **Buzzer** | `+` / `-` | `D10` / `GND` | Alerta acústica ≤ 30 cm y corte ≤ 20 cm en reversa |

## 2. Seguridad, Buffer Offline y Energía Implementados
- **Cifrado + Integridad + Anti-Replay en HC-05:** Todas las tramas viajan en formato `[SEQ|CMD|VAL|CRC]` con **CRC-16/CCITT-FALSE**, secuencia incremental y cifrado **AES-128-CBC + IV aleatorio + PKCS#7 + Base64** (`Aes128Cbc.h`).
- **Autenticación Mutua Challenge-Response (`AUTH`):** Antes de aceptar comandos de movimiento, Android y Arduino intercambian nonces de 32 bits (`C:<cNonce>` → `V:<cNonce>:<vNonce>` → `OK:<vNonce>` → `READY`).
- **Reconexión Automática + Fail-Safe:** Si cae el socket Bluetooth SPP o Wi-Fi TCP, se aplica parada Fail-Safe inmediata y la app Android reintenta la reconexión automáticamente con retroceso progresivo.
- **Buffer Offline en Arduino (SRAM + EEPROM):** Almacena hasta 16 registros en anillo SRAM y 8 eventos críticos persistentes en EEPROM; al reconectar y autenticar se sincronizan automáticamente (`BUF:...`) hacia Android y Cloud Firestore.
- **Medición y Optimización Activa de Energía:** Arduino mide `Vcc` real vía referencia interna `1.1V` bandgap, desactiva `SPI`/`TWI`/`ADC` cuando no se usan, aplica `SLEEP_MODE_IDLE`, muestreo adaptativo HC-SR04 (`120/400/1000 ms`) y apagado automático de backlight LCD. Android mide batería/`mV`/`mA`/`mW`/`°C` en tiempo real y permite activar **Modo Eco**.

## 3. Cómo cargar el firmware en Arduino IDE
1. Abre `arduino/VehiculoIoT_Arduino/VehiculoIoT_Arduino.ino` en **Arduino IDE** (cierra y vuelve a abrir si ya estaba abierto).
2. Verifica que `Aes128Cbc.h` esté en la misma carpeta (**no requiere instalar librerías externas**).
3. Selecciona tu placa (`Arduino Uno`) y puerto COM, y presiona **Subir**.
4. Empareja el módulo **HC-05** en tu teléfono Android (PIN por defecto: `1234` o `0000`).
5. Para diagnóstico local por USB (9600 bps), puedes enviar `F`, `B`, `S` o `I` (estado de energía/buffer) en el Monitor Serie.
