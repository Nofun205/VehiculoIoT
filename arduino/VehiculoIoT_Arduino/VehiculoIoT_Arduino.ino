/*
 * VehiculoIoT - Firmware Arduino Uno (Seguridad AES-128-CBC + Auth Mutua + Buffer Offline + Energia)
 * Hardware (pinout exacto):
 *  - Bluetooth HC-05:              TXD -> D13 | RXD -> D12 (9600 bps, AES-128-CBC + CRC-16 + Auth Mutua)
 *  - Motor 1 (28BYJ-48 + ULN2003): IN1 -> D2  | IN2 -> D3  | IN3 -> D4  | IN4 -> D5
 *  - Motor 2 (28BYJ-48 + ULN2003): IN1 -> A0  | IN2 -> A1  | IN3 -> A2  | IN4 -> A3
 *  - Sensor Ultrasonico HC-SR04:   TRIG -> D6 | ECHO -> D7 | VCC -> 5V  | GND -> GND
 *  - LCD 1602A I2C (software):     SCL -> D8  | SDA -> D9  (direccion 0x27)
 *  - Buzzer:                       +   -> D10 | -   -> GND
 *
 * Librerias requeridas: NINGUNA externa (solo core Arduino + Aes128Cbc.h en esta misma carpeta).
 */

#include <SoftwareSerial.h>
#include <EEPROM.h>
#include <avr/power.h>
#include <avr/sleep.h>
#include "Aes128Cbc.h"

// ==========================================
// CLAVE AES-128 COMPARTIDA (16 BYTES EXACTOS)
// Debe coincidir con BluetoothSppRepository.kt
// ==========================================
static const uint8_t AES_KEY[16] = {
  'I','N','A','C','A','P','_','I','O','T','_','2','7','4','0','0'
};
uint8_t aesRoundKey[176];

// ==========================================
// BLUETOOTH HC-05 (TXD -> D13 | RXD -> D12)
// ==========================================
const uint8_t PIN_BT_RX = 13; // Conectar a TXD del HC-05
const uint8_t PIN_BT_TX = 12; // Conectar a RXD del HC-05
SoftwareSerial Bluetooth(PIN_BT_RX, PIN_BT_TX);

// ==========================================
// MOTORES 28BYJ-48 + ULN2003 (CONTROL NO BLOQUEANTE)
// ==========================================
const uint8_t M1_PINS[4] = {2, 3, 4, 5};     // IN1->D2, IN2->D3, IN3->D4, IN4->D5
const uint8_t M2_PINS[4] = {A0, A1, A2, A3}; // IN1->A0, IN2->A1, IN3->A2, IN4->A3

// Sentido de giro de cada motor (cambiar de 1 a -1 si un motor gira al reves)
const int8_t SENTIDO_MOTOR1 = 1;
const int8_t SENTIDO_MOTOR2 = 1;

// Velocidad dinamica: 10 RPM por defecto (~2930 us/paso), ajustable via PWM 0..255
unsigned long intervaloPasoUs = 2930UL;

// Secuencia full-step 2 fases (alto torque y giro simetrico en ambos sentidos)
const uint8_t STEP_SEQ[4][4] = {
  {HIGH, HIGH, LOW,  LOW },
  {LOW,  HIGH, HIGH, LOW },
  {LOW,  LOW,  HIGH, HIGH},
  {HIGH, LOW,  LOW,  HIGH}
};

// ==========================================
// SENSOR ULTRASONICO HC-SR04 (TRIG->D6, ECHO->D7)
// ==========================================
const uint8_t PIN_TRIG = 6;
const uint8_t PIN_ECHO = 7;
const int UMBRAL_DISTANCIA = 20;         // <= 20 cm: detiene reversa + bocina continua
const int DISTANCIA_ALERTA_BUZZER = 30;  // 21..30 cm: pitido de alerta (> 30 cm: silencio)
const int DISTANCIA_MAXIMA = 400;
const int SIN_ECO = 999;

// Muestreo adaptativo del sensor segun movimiento y Modo Eco
const unsigned long SENSOR_MS_MOVIMIENTO = 120UL;
const unsigned long SENSOR_MS_REPOSO     = 400UL;
const unsigned long SENSOR_MS_ECO        = 1000UL;

// Watchdog Fail-Safe (corte > 1500 ms sin trama valida; tolera Eco HB 600 ms en 9600 bps)
const unsigned long WATCHDOG_TIMEOUT_MS  = 1500UL;
const unsigned long LCD_BACKLIGHT_IDLE_MS = 15000UL;
const unsigned long VCC_SAMPLE_MS        = 5000UL;
const unsigned long OFFLINE_LOG_MS       = 6000UL;

// ==========================================
// LCD 1602A CON ADAPTADOR I2C (SCL->D8, SDA->D9)
// ==========================================
const byte LCD_SCL = 8;
const byte LCD_SDA = 9;
const byte LCD_DIRECCION = 0x27;
const byte LCD_LUZ = 0x08;
const byte LCD_RS = 0x01;
const byte LCD_EN = 0x04;
bool lcdLuzActiva = true;

// ==========================================
// BUZZER (D10)
// ==========================================
const uint8_t PIN_BUZZER = 10;
const unsigned long INTERVALO_BEEP_RAPIDO = 200UL;

// ==========================================
// BUFFER OFFLINE (SRAM CIRCULAR + EEPROM PERSISTENTE)
// ==========================================
struct RegistroOffline {
  uint16_t distCm;
  uint16_t vccMv;
  uint8_t flags;        // bit0=failSafe, bit1=obstaculo, bit2=manual, bit3=eco
  uint8_t codigoEvento; // 1=OBST, 2=FAILSAFE, 3=OFFLINE, 4=EMG, 5=AUTH_FAIL
};

const uint8_t EVT_OBSTACULO = 1;
const uint8_t EVT_FAILSAFE  = 2;
const uint8_t EVT_OFFLINE   = 3;
const uint8_t EVT_EMG       = 4;
const uint8_t EVT_AUTH_FAIL = 5;

const uint8_t BUF_SRAM_CAP = 16;
RegistroOffline bufSram[BUF_SRAM_CAP];
uint8_t bufHead = 0;
uint8_t bufTail = 0;
uint8_t bufCount = 0;

// Cabecera EEPROM: [0]='V', [1]='I', [2]=count (0..8), [3]=head, [4..51]=8 registros * 6 bytes
const uint8_t BUF_EEPROM_CAP = 8;
const int EEPROM_ADDR_MAGIC0 = 0;
const int EEPROM_ADDR_MAGIC1 = 1;
const int EEPROM_ADDR_COUNT  = 2;
const int EEPROM_ADDR_HEAD   = 3;
const int EEPROM_ADDR_DATA   = 4;

// ==========================================
// BUFFERS COMPARTIDOS DE PROTOCOLO (BAJO USO SRAM)
// ==========================================
char btRxLine[196];
uint8_t btRxLen = 0;
char plainFrameBuf[132];

// ==========================================
// VARIABLES DE ESTADO DEL VEHICULO Y SEGURIDAD
// ==========================================
char movimiento = 'S'; // 'F', 'B', 'L', 'R', 'S'
uint8_t velocidadPwm = 0;
bool motoresHabilitados = true;
bool modoAsistido = true;
bool failSafeActivado = false;
bool obstaculoDetectado = false;
bool buzzerEncendido = false;
bool ecoActivo = false;

bool sesionAutenticada = false;
bool authPendiente = false;
char pendingVehicleNonce[9] = {0};

unsigned long lastRxSeq = 0;
unsigned long txSeq = 0;
unsigned long ultimoRxMs = 0;
unsigned long ultimaActividadMs = 0;

uint8_t pasoMotor1 = 0;
uint8_t pasoMotor2 = 0;
unsigned long ultimoPasoUs = 0;

int distanciaActual = SIN_ECO;
uint16_t vccActualMv = 5000;
uint16_t consumoEstimadoMa = 75;

int ultimaDistanciaPantalla = -1;
char ultimoMovimientoPantalla = '\0';
bool ultimoObstaculoPantalla = false;
bool ultimoAuthPantalla = false;
bool ultimoFailSafePantalla = false;

unsigned long ultimaLecturaSensor = 0;
unsigned long ultimaMedicionVcc = 0;
unsigned long ultimoLogOffline = 0;
unsigned long ultimoCambioBuzzer = 0;

char alertaActual[36] = "Nominal";

// ==========================================
// PROTOTIPOS
// ==========================================
void serviceMotores();
void apagarBobinasMotores();
void actualizarPantalla();

// ==========================================
// CONTROL DE MOTORES (NO BLOQUEANTE)
// ==========================================
void aplicarPasoMotor(const uint8_t pins[4], uint8_t paso) {
  for (uint8_t i = 0; i < 4; i++) {
    digitalWrite(pins[i], STEP_SEQ[paso][i]);
  }
}

void apagarBobinasMotores() {
  for (uint8_t i = 0; i < 4; i++) {
    digitalWrite(M1_PINS[i], LOW);
    digitalWrite(M2_PINS[i], LOW);
  }
}

void actualizarIntervaloPasoDesdePwm(uint8_t pwm) {
  // Escala PWM (0..255) a rango util de 28BYJ-48: 4 RPM (7320 us) .. 12 RPM (2440 us)
  uint8_t efectivo = (pwm < 40) ? 40 : pwm;
  unsigned long span = 7320UL - 2440UL;
  intervaloPasoUs = 7320UL - (((unsigned long)(efectivo - 40) * span) / 215UL);
}

void serviceMotores() {
  if (movimiento == 'S' || failSafeActivado || !motoresHabilitados) {
    return;
  }
  if (movimiento == 'B' && modoAsistido && obstaculoDetectado) {
    return;
  }

  unsigned long ahoraUs = micros();
  if (ahoraUs - ultimoPasoUs < intervaloPasoUs) {
    return;
  }
  ultimoPasoUs = ahoraUs;

  int8_t dir1Base = 0;
  int8_t dir2Base = 0;
  if (movimiento == 'F') {
    dir1Base = 1;
    dir2Base = 1;
  } else if (movimiento == 'B') {
    dir1Base = -1;
    dir2Base = -1;
  } else if (movimiento == 'L') {
    dir1Base = -1;
    dir2Base = 1;
  } else if (movimiento == 'R') {
    dir1Base = 1;
    dir2Base = -1;
  } else {
    return;
  }

  int8_t dir1 = dir1Base * SENTIDO_MOTOR1;
  int8_t dir2 = dir2Base * SENTIDO_MOTOR2;

  pasoMotor1 = (uint8_t)((pasoMotor1 + (dir1 > 0 ? 1 : 3)) & 0x03);
  pasoMotor2 = (uint8_t)((pasoMotor2 + (dir2 > 0 ? 1 : 3)) & 0x03);

  aplicarPasoMotor(M1_PINS, pasoMotor1);
  aplicarPasoMotor(M2_PINS, pasoMotor2);
}

// ==========================================
// MEDICION REAL DE VCC (BANDGAP 1.1V) Y ENERGIA MCU
// ==========================================
uint16_t leerVccMv() {
  power_adc_enable();
  ADCSRA |= _BV(ADEN);

  // Selecciona AVcc como referencia y canal interno 1.1V bandgap (ATmega328P)
  ADMUX = _BV(REFS0) | _BV(MUX3) | _BV(MUX2) | _BV(MUX1);
  delay(2);
  ADCSRA |= _BV(ADSC);
  while (bit_is_set(ADCSRA, ADSC)) {
    serviceMotores();
  }

  uint8_t low = ADCL;
  uint8_t high = ADCH;
  uint16_t lectura = ((uint16_t)high << 8) | low;

  // Apaga ADC inmediatamente para reducir consumo energetico
  ADCSRA &= ~_BV(ADEN);
  power_adc_disable();

  if (lectura == 0) return 5000;
  unsigned long mv = 1125300UL / (unsigned long)lectura;
  if (mv > 6000UL) mv = 6000UL;
  return (uint16_t)mv;
}

uint16_t estimarConsumoMa() {
  uint16_t ma = ecoActivo ? 26 : 42;         // ATmega328P (Idle/Eco vs Activo)
  ma += sesionAutenticada ? 30 : 15;         // Modulo HC-05 enlazado vs espera
  if (lcdLuzActiva) ma += 20;                // Backlight LCD 1602A
  if (buzzerEncendido) ma += 25;             // Buzzer activo D10
  if (movimiento != 'S' && !failSafeActivado && motoresHabilitados &&
      !(movimiento == 'B' && modoAsistido && obstaculoDetectado)) {
    ma += 180;                               // 2x 28BYJ-48 + ULN2003 en movimiento
  }
  return ma;
}

// ==========================================
// COMUNICACION LCD 1602A I2C POR SOFTWARE
// ==========================================
void lcdI2CIniciar() {
  pinMode(LCD_SDA, INPUT_PULLUP);
  pinMode(LCD_SCL, INPUT_PULLUP);
  delayMicroseconds(5);
  pinMode(LCD_SDA, OUTPUT);
  digitalWrite(LCD_SDA, LOW);
  delayMicroseconds(5);
  pinMode(LCD_SCL, OUTPUT);
  digitalWrite(LCD_SCL, LOW);
}

void lcdI2CDetener() {
  pinMode(LCD_SDA, OUTPUT);
  digitalWrite(LCD_SDA, LOW);
  pinMode(LCD_SCL, INPUT_PULLUP);
  delayMicroseconds(5);
  pinMode(LCD_SDA, INPUT_PULLUP);
}

void lcdEnviarByteI2C(byte dato) {
  for (int i = 7; i >= 0; i--) {
    if (dato & (1 << i)) {
      pinMode(LCD_SDA, INPUT_PULLUP);
    } else {
      pinMode(LCD_SDA, OUTPUT);
      digitalWrite(LCD_SDA, LOW);
    }
    delayMicroseconds(5);
    pinMode(LCD_SCL, INPUT_PULLUP);
    delayMicroseconds(5);
    pinMode(LCD_SCL, OUTPUT);
    digitalWrite(LCD_SCL, LOW);
  }
  pinMode(LCD_SDA, INPUT_PULLUP);
  delayMicroseconds(5);
  pinMode(LCD_SCL, INPUT_PULLUP);
  delayMicroseconds(5);
  pinMode(LCD_SCL, OUTPUT);
  digitalWrite(LCD_SCL, LOW);
}

void lcdEscribirPCF(byte valor) {
  lcdI2CIniciar();
  lcdEnviarByteI2C(LCD_DIRECCION << 1);
  lcdEnviarByteI2C(valor | (lcdLuzActiva ? LCD_LUZ : 0x00));
  lcdI2CDetener();
}

void lcdSetBacklight(bool encender) {
  if (lcdLuzActiva == encender) return;
  lcdLuzActiva = encender;
  lcdEscribirPCF(0x00);
}

void lcdPulsoEnable(byte valor) {
  lcdEscribirPCF(valor | LCD_EN);
  delayMicroseconds(1);
  lcdEscribirPCF(valor & ~LCD_EN);
  delayMicroseconds(50);
}

void lcdEnviarNibble(byte nibble, byte modo) {
  byte dato = (nibble & 0xF0) | modo;
  lcdEscribirPCF(dato);
  lcdPulsoEnable(dato);
}

void lcdComando(byte cmd) {
  lcdEnviarNibble(cmd & 0xF0, 0);
  lcdEnviarNibble((cmd << 4) & 0xF0, 0);
  if (cmd == 0x01 || cmd == 0x02) {
    delay(2);
  }
}

void lcdCaracter(char c) {
  lcdEnviarNibble(c & 0xF0, LCD_RS);
  lcdEnviarNibble((c << 4) & 0xF0, LCD_RS);
}

void lcdCursor(byte col, byte fila) {
  byte offset = (fila == 0) ? 0x00 : 0x40;
  lcdComando(0x80 | (offset + col));
}

void lcdTexto(const char *texto) {
  while (*texto) {
    lcdCaracter(*texto++);
  }
}

void lcdInicializar() {
  delay(50);
  lcdEscribirPCF(0x00);
  delay(10);
  lcdEnviarNibble(0x30, 0);
  delay(5);
  lcdEnviarNibble(0x30, 0);
  delayMicroseconds(150);
  lcdEnviarNibble(0x30, 0);
  lcdEnviarNibble(0x20, 0);
  lcdComando(0x28); // 4 bits, 2 lineas
  lcdComando(0x0C); // Display encendido, cursor apagado
  lcdComando(0x06); // Incremento automatico
  lcdComando(0x01); // Limpiar pantalla
}

void actualizarPantalla() {
  if (distanciaActual == ultimaDistanciaPantalla &&
      movimiento == ultimoMovimientoPantalla &&
      obstaculoDetectado == ultimoObstaculoPantalla &&
      sesionAutenticada == ultimoAuthPantalla &&
      failSafeActivado == ultimoFailSafePantalla) {
    return;
  }

  ultimaDistanciaPantalla = distanciaActual;
  ultimoMovimientoPantalla = movimiento;
  ultimoObstaculoPantalla = obstaculoDetectado;
  ultimoAuthPantalla = sesionAutenticada;
  ultimoFailSafePantalla = failSafeActivado;

  char linea1[17];
  if (distanciaActual == SIN_ECO) {
    snprintf(linea1, sizeof(linea1), "D:---cm %s B%02u",
             sesionAutenticada ? "AES" : "OFF", (unsigned int)bufCount);
  } else {
    snprintf(linea1, sizeof(linea1), "D:%3dcm %s B%02u",
             distanciaActual, sesionAutenticada ? "AES" : "OFF", (unsigned int)bufCount);
  }

  const char *linea2 = "Detenido AES-128";
  if (failSafeActivado) {
    linea2 = "FAIL-SAFE ACTIVO";
  } else if (obstaculoDetectado && movimiento == 'B') {
    linea2 = "OBSTACULO <=20cm";
  } else if (movimiento == 'F') {
    linea2 = "Avanzando (AES) ";
  } else if (movimiento == 'B') {
    linea2 = "Reversa (AES)   ";
  } else if (movimiento == 'L') {
    linea2 = "Giro Izq (AES)  ";
  } else if (movimiento == 'R') {
    linea2 = "Giro Der (AES)  ";
  } else if (!sesionAutenticada) {
    linea2 = "Esperando AUTH..";
  }

  lcdCursor(0, 0);
  lcdTexto(linea1);
  lcdCursor(0, 1);
  lcdTexto(linea2);
}

// ==========================================
// BUFFER OFFLINE EN SRAM Y EEPROM
// ==========================================
uint8_t construirFlagsRegistro() {
  uint8_t f = 0;
  if (failSafeActivado) f |= 0x01;
  if (obstaculoDetectado) f |= 0x02;
  if (!modoAsistido) f |= 0x04;
  if (ecoActivo) f |= 0x08;
  return f;
}

void guardarEnEepromCritico(const RegistroOffline &rec) {
  if (EEPROM.read(EEPROM_ADDR_MAGIC0) != 'V' || EEPROM.read(EEPROM_ADDR_MAGIC1) != 'I') {
    EEPROM.update(EEPROM_ADDR_MAGIC0, 'V');
    EEPROM.update(EEPROM_ADDR_MAGIC1, 'I');
    EEPROM.update(EEPROM_ADDR_COUNT, 0);
    EEPROM.update(EEPROM_ADDR_HEAD, 0);
  }

  uint8_t count = EEPROM.read(EEPROM_ADDR_COUNT);
  uint8_t head = EEPROM.read(EEPROM_ADDR_HEAD);
  if (count > BUF_EEPROM_CAP) count = 0;
  if (head >= BUF_EEPROM_CAP) head = 0;

  int addr = EEPROM_ADDR_DATA + (int)(head * sizeof(RegistroOffline));
  const uint8_t *raw = (const uint8_t *)&rec;
  for (uint8_t i = 0; i < sizeof(RegistroOffline); i++) {
    EEPROM.update(addr + i, raw[i]);
  }

  head = (uint8_t)((head + 1) % BUF_EEPROM_CAP);
  if (count < BUF_EEPROM_CAP) count++;
  EEPROM.update(EEPROM_ADDR_HEAD, head);
  EEPROM.update(EEPROM_ADDR_COUNT, count);
}

void limpiarContadorEeprom() {
  EEPROM.update(EEPROM_ADDR_MAGIC0, 'V');
  EEPROM.update(EEPROM_ADDR_MAGIC1, 'I');
  EEPROM.update(EEPROM_ADDR_COUNT, 0);
  EEPROM.update(EEPROM_ADDR_HEAD, 0);
}

void encolarRegistroOffline(uint8_t codigoEvento, bool persistirEeprom) {
  RegistroOffline rec;
  rec.distCm = (uint16_t)((distanciaActual == SIN_ECO) ? DISTANCIA_MAXIMA : distanciaActual);
  rec.vccMv = vccActualMv;
  rec.flags = construirFlagsRegistro();
  rec.codigoEvento = codigoEvento;

  bufSram[bufHead] = rec;
  bufHead = (uint8_t)((bufHead + 1) % BUF_SRAM_CAP);
  if (bufCount < BUF_SRAM_CAP) {
    bufCount++;
  } else {
    bufTail = (uint8_t)((bufTail + 1) % BUF_SRAM_CAP);
  }

  if (persistirEeprom) {
    guardarEnEepromCritico(rec);
  }
}

bool desencolarRegistroOffline(RegistroOffline &outRec) {
  if (bufCount == 0) return false;
  outRec = bufSram[bufTail];
  bufTail = (uint8_t)((bufTail + 1) % BUF_SRAM_CAP);
  bufCount--;
  if (bufCount == 0) {
    limpiarContadorEeprom();
  }
  return true;
}

void cargarBufferDesdeEeprom() {
  if (EEPROM.read(EEPROM_ADDR_MAGIC0) != 'V' || EEPROM.read(EEPROM_ADDR_MAGIC1) != 'I') {
    limpiarContadorEeprom();
    return;
  }
  uint8_t count = EEPROM.read(EEPROM_ADDR_COUNT);
  uint8_t head = EEPROM.read(EEPROM_ADDR_HEAD);
  if (count == 0 || count > BUF_EEPROM_CAP || head >= BUF_EEPROM_CAP) {
    return;
  }

  uint8_t startIdx = (uint8_t)((head + BUF_EEPROM_CAP - count) % BUF_EEPROM_CAP);
  for (uint8_t i = 0; i < count; i++) {
    uint8_t slot = (uint8_t)((startIdx + i) % BUF_EEPROM_CAP);
    int addr = EEPROM_ADDR_DATA + (int)(slot * sizeof(RegistroOffline));
    RegistroOffline rec;
    uint8_t *raw = (uint8_t *)&rec;
    for (uint8_t b = 0; b < sizeof(RegistroOffline); b++) {
      raw[b] = EEPROM.read(addr + b);
    }
    bufSram[bufHead] = rec;
    bufHead = (uint8_t)((bufHead + 1) % BUF_SRAM_CAP);
    if (bufCount < BUF_SRAM_CAP) {
      bufCount++;
    } else {
      bufTail = (uint8_t)((bufTail + 1) % BUF_SRAM_CAP);
    }
  }
}

// ==========================================
// CRC-16/CCITT-FALSE Y PROTOCOLO CIFRADO AES-128-CBC
// ==========================================
uint16_t computeCrc16(const char *data, size_t len) {
  uint16_t crc = 0xFFFF;
  for (size_t i = 0; i < len; i++) {
    crc ^= ((uint16_t)(uint8_t)data[i]) << 8;
    for (uint8_t b = 0; b < 8; b++) {
      if (crc & 0x8000) {
        crc = (uint16_t)((crc << 1) ^ 0x1021);
      } else {
        crc = (uint16_t)(crc << 1);
      }
    }
  }
  return crc;
}

bool esHex8Valido(const char *s) {
  if (strlen(s) != 8) return false;
  for (uint8_t i = 0; i < 8; i++) {
    char c = s[i];
    bool ok = (c >= '0' && c <= '9') || (c >= 'A' && c <= 'F') || (c >= 'a' && c <= 'f');
    if (!ok) return false;
  }
  return true;
}

void generarNonceHex8(char out[9]) {
  unsigned long entropia = micros() ^ (millis() << 13) ^ ((unsigned long)random(0x7FFFFFFF));
  snprintf(out, 9, "%08lX", entropia);
}

void enviarTramaCifrada(const char *cmd, const char *val) {
  txSeq++;

  char body[112];
  snprintf(body, sizeof(body), "%lu|%s|%s", txSeq, cmd, val);
  uint16_t crc = computeCrc16(body, strlen(body));

  snprintf(plainFrameBuf, sizeof(plainFrameBuf), "[%s|%04X]", body, crc);

  // Reutiliza btRxLine (ya decodificado en plainFrameBuf) para ahorrar 196 B de stack en Uno
  if (!aes128CbcEncryptBase64(plainFrameBuf, aesRoundKey, btRxLine, sizeof(btRxLine))) {
    return;
  }

  for (size_t i = 0; btRxLine[i] != '\0'; i++) {
    Bluetooth.write((uint8_t)btRxLine[i]);
    serviceMotores();
  }
  Bluetooth.write('\n');
  btRxLine[0] = '\0';
  serviceMotores();
}

const char *obtenerEstadoMotorTexto() {
  if (failSafeActivado) return "FAIL-SAFE";
  if (!motoresHabilitados) return "DESHABILITADO";
  if (movimiento == 'B' && modoAsistido && obstaculoDetectado) return "BLOQUEADO OT";
  if (movimiento == 'F') return "AVANZANDO";
  if (movimiento == 'B') return "RETROCEDIENDO";
  if (movimiento == 'L') return "IZQUIERDA";
  if (movimiento == 'R') return "DERECHA";
  return "DETENIDO";
}

void enviarTelemetriaCifrada() {
  // Si hay registros acumulados offline en SRAM/EEPROM, sincroniza 1 por ciclo de telemetria
  RegistroOffline rec;
  if (desencolarRegistroOffline(rec)) {
    const char *evtName = "OFFLINE";
    if (rec.codigoEvento == EVT_OBSTACULO) evtName = "OBST<=20cm";
    else if (rec.codigoEvento == EVT_FAILSAFE) evtName = "FAILSAFE_WD";
    else if (rec.codigoEvento == EVT_EMG) evtName = "EMG_STOP";
    else if (rec.codigoEvento == EVT_AUTH_FAIL) evtName = "AUTH_FAIL";

    const char *modoTxt = (rec.flags & 0x04) ? "Manual" : "Asistido";
    const char *motorTxt = (rec.flags & 0x01) ? "FAIL-SAFE" : "OFFLINE_BUF";
    int fsFlag = (rec.flags & 0x01) ? 1 : 0;
    int ecoFlag = (rec.flags & 0x08) ? 1 : 0;

    char valBuf[96];
    snprintf(valBuf, sizeof(valBuf), "%u,0,%s,%s,%d,BUF:%s,%u,%u,%u,%d",
             (unsigned int)rec.distCm,
             motorTxt,
             modoTxt,
             fsFlag,
             evtName,
             (unsigned int)rec.vccMv,
             (unsigned int)consumoEstimadoMa,
             (unsigned int)bufCount,
             ecoFlag);
    enviarTramaCifrada("TEL", valBuf);
    return;
  }

  int distEnviar = (distanciaActual == SIN_ECO) ? DISTANCIA_MAXIMA : distanciaActual;
  const char *modoTxt = modoAsistido ? "Asistido" : "Manual";
  int fsFlag = failSafeActivado ? 1 : 0;
  int ecoFlag = ecoActivo ? 1 : 0;
  uint8_t pwmEnviar = (movimiento == 'S' || failSafeActivado || !motoresHabilitados) ? 0 : velocidadPwm;

  char valBuf[96];
  snprintf(valBuf, sizeof(valBuf), "%d,%u,%s,%s,%d,%s,%u,%u,%u,%d",
           distEnviar,
           (unsigned int)pwmEnviar,
           obtenerEstadoMotorTexto(),
           modoTxt,
           fsFlag,
           alertaActual,
           (unsigned int)vccActualMv,
           (unsigned int)consumoEstimadoMa,
           (unsigned int)bufCount,
           ecoFlag);
  enviarTramaCifrada("TEL", valBuf);
}

// ==========================================
// SENSOR HC-SR04 (NO BLOQUEANTE PARA MOTORES)
// ==========================================
int medirDistancia() {
  serviceMotores();

  digitalWrite(PIN_TRIG, LOW);
  delayMicroseconds(2);
  digitalWrite(PIN_TRIG, HIGH);
  delayMicroseconds(10);
  digitalWrite(PIN_TRIG, LOW);

  unsigned long tWait = micros();
  while (digitalRead(PIN_ECHO) == HIGH) {
    serviceMotores();
    if (micros() - tWait >= 2000UL) return SIN_ECO;
  }

  tWait = micros();
  while (digitalRead(PIN_ECHO) == LOW) {
    serviceMotores();
    if (micros() - tWait >= 3000UL) return SIN_ECO;
  }

  unsigned long tStart = micros();
  while (digitalRead(PIN_ECHO) == HIGH) {
    serviceMotores();
    if (micros() - tStart >= 24000UL) return SIN_ECO;
  }

  unsigned long duracion = micros() - tStart;
  int distancia = (int)(duracion / 58UL);
  if (distancia < 2 || distancia > DISTANCIA_MAXIMA) {
    return SIN_ECO;
  }
  return distancia;
}

// ==========================================
// BUZZER DE REVERSA (PIN D10) Y SEGURIDAD OT
// ==========================================
void apagarBuzzer() {
  buzzerEncendido = false;
  digitalWrite(PIN_BUZZER, LOW);
}

void actualizarBuzzerYSeguridad() {
  if (movimiento != 'B') {
    obstaculoDetectado = false;
    apagarBuzzer();
    return;
  }

  if (distanciaActual != SIN_ECO && distanciaActual <= UMBRAL_DISTANCIA) {
    if (!obstaculoDetectado) {
      obstaculoDetectado = true;
      lcdSetBacklight(true);
      ultimaActividadMs = millis();
      if (modoAsistido) {
        apagarBobinasMotores();
        strncpy(alertaActual, "OBSTACULO <=20cm REVERSA", sizeof(alertaActual) - 1);
        alertaActual[sizeof(alertaActual) - 1] = '\0';
        encolarRegistroOffline(EVT_OBSTACULO, true);
        Serial.println(F("OT: OBSTACULO <= 20 cm, reversa detenida"));
      }
    }
    buzzerEncendido = true;
    digitalWrite(PIN_BUZZER, HIGH);
    return;
  }

  obstaculoDetectado = false;

  if (distanciaActual == SIN_ECO || distanciaActual > DISTANCIA_ALERTA_BUZZER) {
    apagarBuzzer();
    return;
  }

  unsigned long ahora = millis();
  if (ahora - ultimoCambioBuzzer >= INTERVALO_BEEP_RAPIDO) {
    ultimoCambioBuzzer = ahora;
    buzzerEncendido = !buzzerEncendido;
    digitalWrite(PIN_BUZZER, buzzerEncendido ? HIGH : LOW);
  }
}

void activarFailSafeWatchdog() {
  failSafeActivado = true;
  motoresHabilitados = false;
  movimiento = 'S';
  velocidadPwm = 0;
  sesionAutenticada = false;
  authPendiente = false;
  lastRxSeq = 0;
  txSeq = 0;
  apagarBobinasMotores();
  apagarBuzzer();
  strncpy(alertaActual, "FAIL-SAFE WATCHDOG >1.5s", sizeof(alertaActual) - 1);
  alertaActual[sizeof(alertaActual) - 1] = '\0';
  encolarRegistroOffline(EVT_FAILSAFE, true);
  Serial.println(F("FAIL-SAFE: Watchdog expirado, motores detenidos"));
  actualizarPantalla();
}

// ==========================================
// PROCESAR TRAMA DESCIFRADA [SEQ|CMD|VAL|CRC]
// ==========================================
void procesarTramaValida(unsigned long seq, const char *cmd, const char *val) {
  ultimoRxMs = millis();

  // 1. Handshake de Autenticacion Mutua (Challenge-Response)
  if (strcmp(cmd, "AUTH") == 0) {
    if (strncmp(val, "C:", 2) == 0 && esHex8Valido(val + 2)) {
      generarNonceHex8(pendingVehicleNonce);
      sesionAutenticada = false;
      authPendiente = true;
      lastRxSeq = seq;
      txSeq = 0;

      char challenge[24];
      snprintf(challenge, sizeof(challenge), "V:%s:%s", val + 2, pendingVehicleNonce);
      enviarTramaCifrada("AUTH", challenge);
      Serial.println(F("AUTH: Reto enviado al cliente Android"));
      return;
    }

    if (strncmp(val, "OK:", 3) == 0 && authPendiente) {
      if (strcasecmp(val + 3, pendingVehicleNonce) == 0) {
        sesionAutenticada = true;
        authPendiente = false;
        ultimaActividadMs = millis();
        if (!ecoActivo) lcdSetBacklight(true);
        enviarTramaCifrada("AUTH", "READY");
        Serial.println(F("AUTH: Autenticacion mutua VERIFICADA"));
        actualizarPantalla();
      } else {
        sesionAutenticada = false;
        authPendiente = false;
        encolarRegistroOffline(EVT_AUTH_FAIL, true);
        Serial.println(F("AUTH: Nonce invalido, acceso rechazado"));
      }
      return;
    }
    return;
  }

  // Bloquea cualquier comando operativo si la autenticacion mutua no ha sido completada
  if (!sesionAutenticada) {
    Serial.println(F("SEGURIDAD: Comando rechazado sin autenticacion mutua"));
    return;
  }

  // 2. Heartbeat -> responde con telemetria cifrada (o sincroniza 1 registro del buffer offline)
  if (strcmp(cmd, "HB") == 0) {
    enviarTelemetriaCifrada();
    return;
  }

  // 3. Optimizacion activa de energia (PWR=1 Eco / PWR=0 Normal)
  if (strcmp(cmd, "PWR") == 0) {
    ecoActivo = (val[0] == '1');
    if (ecoActivo) {
      lcdSetBacklight(false);
    } else {
      lcdSetBacklight(true);
      ultimaActividadMs = millis();
    }
    Serial.print(F("PWR: Modo "));
    Serial.println(ecoActivo ? F("ECO") : F("NORMAL"));
    enviarTelemetriaCifrada();
    return;
  }

  ultimaActividadMs = millis();
  if (!ecoActivo) lcdSetBacklight(true);

  if (strcmp(cmd, "RST") == 0) {
    failSafeActivado = false;
    motoresHabilitados = true;
    movimiento = 'S';
    velocidadPwm = 0;
    apagarBobinasMotores();
    apagarBuzzer();
    strncpy(alertaActual, "Nominal", sizeof(alertaActual) - 1);
    Serial.println(F("CMD: RST Fail-Safe reiniciado"));
  } else if (strcmp(cmd, "ENB") == 0) {
    bool en = (val[0] == '1');
    motoresHabilitados = en && !failSafeActivado;
    if (!motoresHabilitados) {
      movimiento = 'S';
      velocidadPwm = 0;
      apagarBobinasMotores();
      apagarBuzzer();
    }
  } else if (strcmp(cmd, "MOD") == 0) {
    modoAsistido = (val[0] == '1');
    if (!modoAsistido) {
      strncpy(alertaActual, "Nominal", sizeof(alertaActual) - 1);
    }
  } else if (strcmp(cmd, "EMG") == 0) {
    motoresHabilitados = false;
    movimiento = 'S';
    velocidadPwm = 0;
    apagarBobinasMotores();
    apagarBuzzer();
    strncpy(alertaActual, "PARADA EMERGENCIA", sizeof(alertaActual) - 1);
    encolarRegistroOffline(EVT_EMG, true);
    Serial.println(F("CMD: EMG parada de emergencia"));
  } else if (strcmp(cmd, "STP") == 0) {
    movimiento = 'S';
    velocidadPwm = 0;
    obstaculoDetectado = false;
    apagarBobinasMotores();
    apagarBuzzer();
  } else if (strcmp(cmd, "FWD") == 0 || strcmp(cmd, "BWD") == 0 ||
             strcmp(cmd, "LFT") == 0 || strcmp(cmd, "RGT") == 0) {
    if (failSafeActivado || !motoresHabilitados) {
      movimiento = 'S';
      velocidadPwm = 0;
      apagarBobinasMotores();
    } else {
      int p = atoi(val);
      if (p < 0) p = 0;
      if (p > 255) p = 255;
      velocidadPwm = (uint8_t)p;
      actualizarIntervaloPasoDesdePwm(velocidadPwm);

      if (strcmp(cmd, "FWD") == 0) {
        movimiento = 'F';
        obstaculoDetectado = false;
        apagarBuzzer();
        strncpy(alertaActual, "Nominal", sizeof(alertaActual) - 1);
      } else if (strcmp(cmd, "BWD") == 0) {
        movimiento = 'B';
        if (modoAsistido && distanciaActual != SIN_ECO && distanciaActual <= UMBRAL_DISTANCIA) {
          obstaculoDetectado = true;
          apagarBobinasMotores();
          strncpy(alertaActual, "OBSTACULO <=20cm REVERSA", sizeof(alertaActual) - 1);
          encolarRegistroOffline(EVT_OBSTACULO, true);
        } else {
          obstaculoDetectado = false;
          strncpy(alertaActual, "Nominal", sizeof(alertaActual) - 1);
        }
      } else if (strcmp(cmd, "LFT") == 0) {
        movimiento = 'L';
        obstaculoDetectado = false;
        apagarBuzzer();
        strncpy(alertaActual, "Nominal", sizeof(alertaActual) - 1);
      } else if (strcmp(cmd, "RGT") == 0) {
        movimiento = 'R';
        obstaculoDetectado = false;
        apagarBuzzer();
        strncpy(alertaActual, "Nominal", sizeof(alertaActual) - 1);
      }
    }
  }

  actualizarPantalla();
  enviarTelemetriaCifrada();
}

void procesarLineaBluetoothCifrada(const char *line) {
  if (line[0] == '\0') return;

  // 1. Descifrar AES-128-CBC + PKCS#7 desde Base64
  if (!aes128CbcDecryptBase64(line, aesRoundKey, plainFrameBuf, sizeof(plainFrameBuf))) {
    Serial.println(F("SEC: Error AES-128-CBC (clave o trama corrupta)"));
    return;
  }

  // 2. Validar delimitadores [SEQ|CMD|VAL|CRC]
  size_t len = strlen(plainFrameBuf);
  if (len < 10 || plainFrameBuf[0] != '[' || plainFrameBuf[len - 1] != ']') {
    Serial.println(F("SEC: Formato trama invalido"));
    return;
  }
  plainFrameBuf[len - 1] = '\0';
  char *content = plainFrameBuf + 1;

  char *lastPipe = strrchr(content, '|');
  if (lastPipe == NULL) return;
  *lastPipe = '\0';
  const char *crcRecStr = lastPipe + 1;

  // 3. Validar integridad CRC-16/CCITT-FALSE sobre "SEQ|CMD|VAL"
  uint16_t crcEsp = computeCrc16(content, strlen(content));
  char crcEspStr[5];
  snprintf(crcEspStr, sizeof(crcEspStr), "%04X", crcEsp);
  if (strcasecmp(crcEspStr, crcRecStr) != 0) {
    Serial.println(F("SEC: CRC-16 invalido, trama descartada"));
    return;
  }

  // 4. Parsear SEQ | CMD | VAL
  char *p1 = strchr(content, '|');
  if (p1 == NULL) return;
  *p1 = '\0';
  char *p2 = strchr(p1 + 1, '|');
  if (p2 == NULL) return;
  *p2 = '\0';

  unsigned long seq = strtoul(content, NULL, 10);
  const char *cmd = p1 + 1;
  const char *val = p2 + 1;

  // 5. Control anti-replay (permite nuevo handshake AUTH C:<nonce> con SEQ<=2 si no hay sesion activa)
  bool esNuevoHandshake = (!sesionAutenticada && strcmp(cmd, "AUTH") == 0 &&
                           strncmp(val, "C:", 2) == 0 && seq >= 1 && seq <= 2);
  if (!esNuevoHandshake && seq <= lastRxSeq) {
    Serial.println(F("SEC: Replay bloqueado (SEQ repetido)"));
    return;
  }
  lastRxSeq = seq;

  procesarTramaValida(seq, cmd, val);
}

// ==========================================
// COMANDOS LOCALES POR MONITOR SERIE USB (BANCO DE PRUEBA)
// ==========================================
void procesarComandoUsbLocal(char c) {
  if (c == '\n' || c == '\r' || c == ' ') return;
  if (c >= 'a' && c <= 'z') c = c - 32;

  ultimaActividadMs = millis();
  lcdSetBacklight(true);

  if (c == 'F') {
    failSafeActivado = false;
    motoresHabilitados = true;
    velocidadPwm = 180;
    actualizarIntervaloPasoDesdePwm(velocidadPwm);
    movimiento = 'F';
    obstaculoDetectado = false;
    apagarBuzzer();
    Serial.println(F("USB TEST: Avanzar"));
  } else if (c == 'B') {
    failSafeActivado = false;
    motoresHabilitados = true;
    velocidadPwm = 180;
    actualizarIntervaloPasoDesdePwm(velocidadPwm);
    movimiento = 'B';
    actualizarBuzzerYSeguridad();
    Serial.println(F("USB TEST: Retroceder"));
  } else if (c == 'S') {
    movimiento = 'S';
    velocidadPwm = 0;
    obstaculoDetectado = false;
    apagarBobinasMotores();
    apagarBuzzer();
    Serial.println(F("USB TEST: Detener"));
  } else if (c == 'I') {
    Serial.print(F("INFO -> Vcc="));
    Serial.print(vccActualMv);
    Serial.print(F("mV | Est="));
    Serial.print(consumoEstimadoMa);
    Serial.print(F("mA | Dist="));
    Serial.print(distanciaActual);
    Serial.print(F("cm | Auth="));
    Serial.print(sesionAutenticada ? F("OK") : F("NO"));
    Serial.print(F(" | Eco="));
    Serial.print(ecoActivo ? F("ON") : F("OFF"));
    Serial.print(F(" | Buf="));
    Serial.println(bufCount);
  }
  actualizarPantalla();
}

// ==========================================
// SETUP Y LOOP PRINCIPAL
// ==========================================
void setup() {
  Serial.begin(9600);
  Bluetooth.begin(9600);

  // Semilla aleatoria con ruido analogico antes de deshabilitar ADC
  randomSeed(analogRead(A5) ^ micros());

  // Expandir clave AES-128 una sola vez
  aesExpandKey128(AES_KEY, aesRoundKey);

  // Optimizacion energetica: deshabilitar perifericos hardware no usados (SPI y TWI)
  power_spi_disable();
  power_twi_disable();

  for (uint8_t i = 0; i < 4; i++) {
    pinMode(M1_PINS[i], OUTPUT);
    pinMode(M2_PINS[i], OUTPUT);
  }
  apagarBobinasMotores();

  pinMode(PIN_TRIG, OUTPUT);
  digitalWrite(PIN_TRIG, LOW);
  pinMode(PIN_ECHO, INPUT);

  pinMode(PIN_BUZZER, OUTPUT);
  apagarBuzzer();

  // Recuperar eventos criticos pendientes desde EEPROM
  cargarBufferDesdeEeprom();

  // Medicion inicial real de Vcc (1.1V bandgap) y desactivacion de ADC
  vccActualMv = leerVccMv();
  consumoEstimadoMa = estimarConsumoMa();

  lcdInicializar();
  lcdCursor(0, 0);
  lcdTexto("VehiculoIoT AES ");
  lcdCursor(0, 1);
  lcdTexto("Auth+Buf+Eco OK ");
  delay(700);

  ultimaActividadMs = millis();
  distanciaActual = medirDistancia();
  actualizarPantalla();

  Serial.println(F("VehiculoIoT listo: AES-128-CBC + CRC-16 + Auth Mutua + Buffer SRAM/EEPROM + Energia MCU"));
  Serial.println(F("USB local: F/B/S para prueba motores, I para diagnostico energia/buffer"));
}

void loop() {
  // 1. Atender pasos de motores primero (giro suave no bloqueante)
  serviceMotores();

  // 2. Recibir lineas Base64 cifradas desde HC-05 (AES-128-CBC + CRC-16 + Auth Mutua)
  while (Bluetooth.available() > 0) {
    char c = (char)Bluetooth.read();
    if (c == '\r') continue;
    if (c == '\n') {
      btRxLine[btRxLen] = '\0';
      btRxLen = 0;
      procesarLineaBluetoothCifrada(btRxLine);
    } else if (btRxLen < sizeof(btRxLine) - 1) {
      btRxLine[btRxLen++] = c;
    } else {
      btRxLen = 0; // Descarta linea sobredimensionada
    }
    serviceMotores();
  }

  // 3. Comandos de diagnostico local por USB Serial (F, B, S, I)
  while (Serial.available() > 0) {
    char c = (char)Serial.read();
    procesarComandoUsbLocal(c);
    serviceMotores();
  }

  unsigned long ahora = millis();

  // 4. Watchdog Fail-Safe cuando hay sesion autenticada activa
  if (sesionAutenticada && (ahora - ultimoRxMs >= WATCHDOG_TIMEOUT_MS)) {
    activarFailSafeWatchdog();
  }

  // 5. Medir distancia HC-SR04 con muestreo adaptativo (120 ms / 400 ms / 1000 ms)
  unsigned long intervaloSensor = SENSOR_MS_MOVIMIENTO;
  if (movimiento == 'S') {
    intervaloSensor = ecoActivo ? SENSOR_MS_ECO : SENSOR_MS_REPOSO;
  }
  if (ahora - ultimaLecturaSensor >= intervaloSensor) {
    ultimaLecturaSensor = ahora;
    distanciaActual = medirDistancia();
    actualizarBuzzerYSeguridad();
    actualizarPantalla();
  } else if (movimiento == 'B') {
    actualizarBuzzerYSeguridad();
  }

  // 6. Medir Vcc real (bandgap 1.1V) y actualizar consumo estimado cada 5 s
  if (ahora - ultimaMedicionVcc >= VCC_SAMPLE_MS) {
    ultimaMedicionVcc = ahora;
    vccActualMv = leerVccMv();
    consumoEstimadoMa = estimarConsumoMa();
  }

  // 7. Guardar telemetria en buffer offline SRAM cada 6 s cuando no hay enlace autenticado
  if (!sesionAutenticada && (ahora - ultimoLogOffline >= OFFLINE_LOG_MS)) {
    ultimoLogOffline = ahora;
    encolarRegistroOffline(EVT_OFFLINE, false);
    actualizarPantalla();
  }

  // 8. Apagado automatico de luz LCD tras 15 s de inactividad (o inmediato en Eco)
  if (lcdLuzActiva && movimiento == 'S' && !obstaculoDetectado &&
      (ecoActivo || (ahora - ultimaActividadMs >= LCD_BACKLIGHT_IDLE_MS))) {
    lcdSetBacklight(false);
    consumoEstimadoMa = estimarConsumoMa();
  }

  // 9. Ahorro de energia CPU (SLEEP_MODE_IDLE) en reposo sin perder RX HC-05 ni timers
  if (movimiento == 'S' && !Bluetooth.available() && !Serial.available()) {
    set_sleep_mode(SLEEP_MODE_IDLE);
    sleep_enable();
    sleep_mode();
    sleep_disable();
  }

  serviceMotores();
}
