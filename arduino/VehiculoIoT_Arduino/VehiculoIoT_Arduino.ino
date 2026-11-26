/*
 * VehiculoIoT - Firmware Arduino Compatible 100% con App Android (TI3042 INACAP)
 * Hardware: Arduino Uno/Nano + Bluetooth HC-05 + Puente H L298N + Sensor HC-SR04
 *
 * Seguridad ISO/IEC 27400:
 *  - Cifrado simétrico AES-128-CBC (IV aleatorio 16B + PKCS#7 + Base64)
 *  - Trama estructurada: [SEQ|CMD|VAL|CRC]
 *  - Integridad: CRC-16/CCITT-FALSE (4 dígitos hex)
 *  - Anti-Replay: validación estricta SEQ > lastRxSeq
 *
 * Seguridad OT (Fail-Safe):
 *  - Watchdog Timeout de 1000 ms (espera Heartbeat cada 400 ms desde Android)
 *  - Si > 1000 ms sin latido: fuerza PWM = 0, detiene motores y exige comando RST
 *  - Interbloqueo OT: en modo Asistido, si distanciaCm < 15 cm bloquea avance (FWD)
 */

#include <SoftwareSerial.h>
#include "Aes128Cbc.h"

// -------- Pines Bluetooth HC-05 --------
const uint8_t PIN_BT_RX = 2; // Conectar a TXD del HC-05
const uint8_t PIN_BT_TX = 3; // Conectar a RXD del HC-05 (usar divisor resistivo 1k/2k a 3.3V)
SoftwareSerial btSerial(PIN_BT_RX, PIN_BT_TX);

// -------- Pines Puente H L298N (Motores DC) --------
const uint8_t PIN_ENA = 5;   // PWM Motor Izquierdo
const uint8_t PIN_IN1 = 6;
const uint8_t PIN_IN2 = 7;
const uint8_t PIN_ENB = 10;  // PWM Motor Derecho
const uint8_t PIN_IN3 = 8;
const uint8_t PIN_IN4 = 9;

// -------- Pines Sensor Ultrasónico HC-SR04 --------
const uint8_t PIN_TRIG = 11;
const uint8_t PIN_ECHO = 12;

// -------- LED Indicador Fail-Safe --------
const uint8_t PIN_LED_FAILSAFE = LED_BUILTIN;

// -------- Constantes Seguridad ISO/IEC 27400 y OT --------
const uint8_t AES_KEY[16] = {
  'I','N','A','C','A','P','_','I','O','T','_','2','7','4','0','0'
};
const unsigned long WATCHDOG_TIMEOUT_MS = 1000UL;
const unsigned long TELEMETRY_INTERVAL_MS = 400UL;
const int OT_INTERLOCK_CM = 15;

uint8_t aesRoundKey[176];

// -------- Estado Operativo del Vehículo --------
unsigned long lastRxSeq = 0;
unsigned long txSeq = 0;
unsigned long lastHeartbeatMs = 0;
unsigned long lastTelemetryMs = 0;
bool sessionStarted = false;

bool motoresHabilitados = false;
bool modoAsistido = true;
bool failSafeActivado = false;
int distanciaCm = 50;
int velocidadPwm = 0;
char estadoMotor[24] = "DETENIDO";
char alertaOt[48] = "Nominal";

// Buffer de recepción Bluetooth (Base64 de trama AES-128)
char rxLine[192];
uint8_t rxPos = 0;

// -------- CRC-16/CCITT-FALSE (idéntico a FrameCodec.kt) --------
uint16_t computeCrc16(const char* data) {
  uint16_t crc = 0xFFFF;
  while (*data) {
    crc ^= ((uint16_t)(uint8_t)(*data++)) << 8;
    for (uint8_t bit = 0; bit < 8; bit++) {
      if (crc & 0x8000) {
        crc = (crc << 1) ^ 0x1021;
      } else {
        crc <<= 1;
      }
    }
  }
  return crc;
}

// -------- Control de Motores (Puente H L298N) --------
void detenerMotores() {
  velocidadPwm = 0;
  analogWrite(PIN_ENA, 0);
  analogWrite(PIN_ENB, 0);
  digitalWrite(PIN_IN1, LOW);
  digitalWrite(PIN_IN2, LOW);
  digitalWrite(PIN_IN3, LOW);
  digitalWrite(PIN_IN4, LOW);
}

void aplicarMovimiento(const char* cmd, int pwm) {
  pwm = constrain(pwm, 0, 255);
  velocidadPwm = pwm;

  if (strcmp(cmd, "FWD") == 0) {
    digitalWrite(PIN_IN1, HIGH); digitalWrite(PIN_IN2, LOW);
    digitalWrite(PIN_IN3, HIGH); digitalWrite(PIN_IN4, LOW);
    strncpy(estadoMotor, "AVANZANDO", sizeof(estadoMotor) - 1);
  } else if (strcmp(cmd, "BWD") == 0) {
    digitalWrite(PIN_IN1, LOW); digitalWrite(PIN_IN2, HIGH);
    digitalWrite(PIN_IN3, LOW); digitalWrite(PIN_IN4, HIGH);
    strncpy(estadoMotor, "RETROCEDIENDO", sizeof(estadoMotor) - 1);
  } else if (strcmp(cmd, "LFT") == 0) {
    digitalWrite(PIN_IN1, LOW); digitalWrite(PIN_IN2, HIGH);
    digitalWrite(PIN_IN3, HIGH); digitalWrite(PIN_IN4, LOW);
    strncpy(estadoMotor, "GIRANDO IZQUIERDA", sizeof(estadoMotor) - 1);
  } else if (strcmp(cmd, "RGT") == 0) {
    digitalWrite(PIN_IN1, HIGH); digitalWrite(PIN_IN2, LOW);
    digitalWrite(PIN_IN3, LOW); digitalWrite(PIN_IN4, HIGH);
    strncpy(estadoMotor, "GIRANDO DERECHA", sizeof(estadoMotor) - 1);
  } else {
    detenerMotores();
    strncpy(estadoMotor, "DETENIDO", sizeof(estadoMotor) - 1);
    return;
  }

  analogWrite(PIN_ENA, pwm);
  analogWrite(PIN_ENB, pwm);
}

// -------- Lectura HC-SR04 (no bloqueante, timeout 25 ms) --------
int leerDistanciaCm() {
  digitalWrite(PIN_TRIG, LOW);
  delayMicroseconds(2);
  digitalWrite(PIN_TRIG, HIGH);
  delayMicroseconds(10);
  digitalWrite(PIN_TRIG, LOW);

  unsigned long duracion = pulseIn(PIN_ECHO, HIGH, 25000UL);
  if (duracion == 0) return 400; // Sin eco cercano
  int cm = (int)(duracion * 0.0343 / 2.0);
  return constrain(cm, 2, 400);
}

// -------- Envío de Telemetría Cifrada AES-128 [SEQ|TEL|VAL|CRC] --------
void enviarTelemetria() {
  txSeq++;
  char body[112];
  snprintf(
    body,
    sizeof(body),
    "%lu|TEL|%d,%d,%s,%s,%d,%s",
    txSeq,
    distanciaCm,
    velocidadPwm,
    estadoMotor,
    modoAsistido ? "Asistido" : "Manual",
    failSafeActivado ? 1 : 0,
    alertaOt
  );

  uint16_t crc = computeCrc16(body);
  char plainFrame[124];
  snprintf(plainFrame, sizeof(plainFrame), "[%s|%04X]", body, crc);

  char b64Out[196];
  if (aes128CbcEncryptBase64(plainFrame, aesRoundKey, b64Out, sizeof(b64Out))) {
    btSerial.println(b64Out);
  }
}

// -------- Procesamiento de Comando Validado --------
void ejecutarComando(const char* cmd, const char* val) {
  sessionStarted = true;
  lastHeartbeatMs = millis();

  if (strcmp(cmd, "HB") == 0) {
    return;
  }

  if (strcmp(cmd, "RST") == 0) {
    failSafeActivado = false;
    detenerMotores();
    strncpy(estadoMotor, "DETENIDO", sizeof(estadoMotor) - 1);
    strncpy(alertaOt, "Nominal", sizeof(alertaOt) - 1);
    digitalWrite(PIN_LED_FAILSAFE, LOW);
    enviarTelemetria();
    return;
  }

  if (strcmp(cmd, "EMG") == 0) {
    detenerMotores();
    motoresHabilitados = false;
    strncpy(estadoMotor, "PARADA EMERGENCIA", sizeof(estadoMotor) - 1);
    strncpy(alertaOt, "PARADA DE EMERGENCIA ACTIVADA", sizeof(alertaOt) - 1);
    enviarTelemetria();
    return;
  }

  if (strcmp(cmd, "ENB") == 0) {
    bool habilitar = (strcmp(val, "1") == 0);
    motoresHabilitados = habilitar && !failSafeActivado;
    if (!motoresHabilitados) {
      detenerMotores();
      strncpy(estadoMotor, "DETENIDO", sizeof(estadoMotor) - 1);
    }
    enviarTelemetria();
    return;
  }

  if (strcmp(cmd, "MOD") == 0) {
    modoAsistido = (strcmp(val, "1") == 0);
    if (!modoAsistido) {
      strncpy(alertaOt, "Nominal", sizeof(alertaOt) - 1);
    }
    enviarTelemetria();
    return;
  }

  if (strcmp(cmd, "STP") == 0) {
    detenerMotores();
    strncpy(estadoMotor, failSafeActivado ? "FAIL-SAFE DETENIDO" : "DETENIDO", sizeof(estadoMotor) - 1);
    enviarTelemetria();
    return;
  }

  // Comandos direccionales FWD / BWD / LFT / RGT
  if (failSafeActivado) {
    detenerMotores();
    strncpy(estadoMotor, "FAIL-SAFE DETENIDO", sizeof(estadoMotor) - 1);
    strncpy(alertaOt, "Fail-Safe activo: requiere RST", sizeof(alertaOt) - 1);
    enviarTelemetria();
    return;
  }

  if (!motoresHabilitados) {
    detenerMotores();
    strncpy(estadoMotor, "MOTORES DESHABILITADOS", sizeof(estadoMotor) - 1);
    enviarTelemetria();
    return;
  }

  if (strcmp(cmd, "FWD") == 0 && modoAsistido && distanciaCm < OT_INTERLOCK_CM) {
    detenerMotores();
    strncpy(estadoMotor, "BLOQUEADO OT", sizeof(estadoMotor) - 1);
    snprintf(alertaOt, sizeof(alertaOt), "INTERBLOQUEO OT: %d cm (<15 cm)", distanciaCm);
    enviarTelemetria();
    return;
  }

  int pwm = atoi(val);
  strncpy(alertaOt, "Nominal", sizeof(alertaOt) - 1);
  aplicarMovimiento(cmd, pwm);
  enviarTelemetria();
}

// -------- Descifrado AES-128 + Validación CRC-16 + Anti-Replay --------
void procesarLineaEntrante(const char* line) {
  char plain[128];
  if (!aes128CbcDecryptBase64(line, aesRoundKey, plain, sizeof(plain))) {
    strncpy(alertaOt, "ALERTA AES-128: trama invalida", sizeof(alertaOt) - 1);
    return;
  }

  size_t len = strlen(plain);
  if (len < 9 || plain[0] != '[' || plain[len - 1] != ']') return;

  // Quitar corchetes '[' y ']'
  plain[len - 1] = '\0';
  char* content = plain + 1;

  // Separar 4 campos: SEQ|CMD|VAL|CRC
  char* p1 = strchr(content, '|');
  if (!p1) return;
  char* p2 = strchr(p1 + 1, '|');
  if (!p2) return;
  char* p3 = strchr(p2 + 1, '|');
  if (!p3) return;

  // Verificar CRC sobre "SEQ|CMD|VAL"
  *p3 = '\0';
  const char* receivedCrcStr = p3 + 1;
  uint16_t expectedCrc = computeCrc16(content);
  uint16_t receivedCrc = (uint16_t)strtoul(receivedCrcStr, NULL, 16);

  if (expectedCrc != receivedCrc) {
    strncpy(alertaOt, "ALERTA INTEGRIDAD: CRC invalido", sizeof(alertaOt) - 1);
    enviarTelemetria();
    return;
  }

  *p1 = '\0';
  *p2 = '\0';
  unsigned long seq = strtoul(content, NULL, 10);
  const char* cmd = p1 + 1;
  const char* val = p2 + 1;

  // Anti-Replay: aceptar solo secuencias estrictamente crecientes
  // (Se permite reinicio si seq == 1 tras nueva conexión Bluetooth)
  if (seq <= lastRxSeq && !(seq == 1 && failSafeActivado)) {
    strncpy(alertaOt, "ALERTA ISO 27400: Replay bloqueado", sizeof(alertaOt) - 1);
    enviarTelemetria();
    return;
  }

  lastRxSeq = seq;
  ejecutarComando(cmd, val);
}

void setup() {
  pinMode(PIN_ENA, OUTPUT);
  pinMode(PIN_IN1, OUTPUT);
  pinMode(PIN_IN2, OUTPUT);
  pinMode(PIN_ENB, OUTPUT);
  pinMode(PIN_IN3, OUTPUT);
  pinMode(PIN_IN4, OUTPUT);
  pinMode(PIN_TRIG, OUTPUT);
  pinMode(PIN_ECHO, INPUT);
  pinMode(PIN_LED_FAILSAFE, OUTPUT);

  detenerMotores();
  digitalWrite(PIN_LED_FAILSAFE, LOW);

  randomSeed(analogRead(A0));
  aesExpandKey128(AES_KEY, aesRoundKey);

  Serial.begin(115200);
  btSerial.begin(9600); // Baudrate por defecto del HC-05 en modo datos
  Serial.println(F("VehiculoIoT Arduino listo (HC-05 9600 bps, AES-128, Fail-Safe 1000 ms)."));
}

void loop() {
  // 1. Leer tramas Bluetooth línea por línea ('\n')
  while (btSerial.available() > 0) {
    char c = (char)btSerial.read();
    if (c == '\n') {
      rxLine[rxPos] = '\0';
      if (rxPos > 0) {
        procesarLineaEntrante(rxLine);
      }
      rxPos = 0;
    } else if (c != '\r') {
      if (rxPos < sizeof(rxLine) - 1) {
        rxLine[rxPos++] = c;
      } else {
        rxPos = 0; // Descartar línea desbordada
      }
    }
  }

  unsigned long now = millis();

  // 2. Watchdog Fail-Safe (>1000 ms sin Heartbeat)
  if (sessionStarted && !failSafeActivado && (now - lastHeartbeatMs > WATCHDOG_TIMEOUT_MS)) {
    detenerMotores();
    motoresHabilitados = false;
    failSafeActivado = true;
    strncpy(estadoMotor, "FAIL-SAFE DETENIDO", sizeof(estadoMotor) - 1);
    strncpy(alertaOt, "FAIL-SAFE: Watchdog Timeout (>1000ms)", sizeof(alertaOt) - 1);
    digitalWrite(PIN_LED_FAILSAFE, HIGH);
    enviarTelemetria();
  }

  // 3. Lectura periódica HC-SR04 + Interbloqueo OT + envío de telemetría (400 ms)
  if (now - lastTelemetryMs >= TELEMETRY_INTERVAL_MS) {
    lastTelemetryMs = now;
    distanciaCm = leerDistanciaCm();

    if (modoAsistido && distanciaCm < OT_INTERLOCK_CM && strcmp(estadoMotor, "AVANZANDO") == 0) {
      detenerMotores();
      strncpy(estadoMotor, "BLOQUEADO OT", sizeof(estadoMotor) - 1);
      snprintf(alertaOt, sizeof(alertaOt), "INTERBLOQUEO OT: %d cm (<15 cm)", distanciaCm);
    }

    if (sessionStarted) {
      enviarTelemetria();
    }
  }
}
