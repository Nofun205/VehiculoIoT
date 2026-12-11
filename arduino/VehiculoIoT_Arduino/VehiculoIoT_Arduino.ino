/*
 * VehiculoIoT - Firmware Arduino Uno compatible 100% con App Android
 * Hardware:
 *  - Bluetooth HC-05: TXD -> D13 | RXD -> D12 (9600 bps, comandos F / B / S, TX telemetria D:<cm>)
 *  - Motor 1 (28BYJ-48 + ULN2003): IN1 -> D2 | IN2 -> D3 | IN3 -> D4 | IN4 -> D5
 *  - Motor 2 (28BYJ-48 + ULN2003): IN1 -> A0 | IN2 -> A1 | IN3 -> A2 | IN4 -> A3
 *  - Sensor Ultrasonico HC-SR04:   TRIG -> D6 | ECHO -> D7 | VCC -> 5V | GND -> GND
 *  - LCD 1602A I2C (software):     SCL -> D8  | SDA -> D9  (direccion 0x27)
 *  - Buzzer:                       +   -> D10 | -   -> GND
 */

#include <SoftwareSerial.h>

// ==========================================
// BLUETOOTH HC-05 (TXD -> D13 | RXD -> D12)
// ==========================================
const uint8_t PIN_BT_RX = 13; // Conectar a TXD del HC-05
const uint8_t PIN_BT_TX = 12; // Conectar a RXD del HC-05
SoftwareSerial Bluetooth(PIN_BT_RX, PIN_BT_TX);

// ==========================================
// MOTORES 28BYJ-48 + ULN2003 (CONTROL NO BLOQUEANTE)
// Conexion directa: IN1, IN2, IN3, IN4 en orden recto
// ==========================================
const uint8_t M1_PINS[4] = {2, 3, 4, 5};     // IN1->D2, IN2->D3, IN3->D4, IN4->D5
const uint8_t M2_PINS[4] = {A0, A1, A2, A3}; // IN1->A0, IN2->A1, IN3->A2, IN4->A3

// Sentido de giro de cada motor (cambiar de 1 a -1 si un motor gira al reves)
const int8_t SENTIDO_MOTOR1 = 1;
const int8_t SENTIDO_MOTOR2 = 1;

// Velocidad: 10 RPM en 28BYJ-48 (2048 pasos/vuelta -> ~2930 us por paso)
const unsigned long INTERVALO_PASO_US = 2930UL;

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
const unsigned long INTERVALO_SENSOR_MS = 120UL;
const unsigned long INTERVALO_ENVIO_BT_MS = 300UL;

// ==========================================
// LCD 1602A CON ADAPTADOR I2C (SCL->D8, SDA->D9)
// ==========================================
const byte LCD_SCL = 8;
const byte LCD_SDA = 9;
const byte LCD_DIRECCION = 0x27;
const byte LCD_LUZ = 0x08;
const byte LCD_RS = 0x01;
const byte LCD_EN = 0x04;

// ==========================================
// BUZZER (D10)
// ==========================================
const uint8_t PIN_BUZZER = 10;
const unsigned long INTERVALO_BEEP_LENTO = 600UL;
const unsigned long INTERVALO_BEEP_RAPIDO = 200UL;

// ==========================================
// VARIABLES DE ESTADO
// ==========================================
char movimiento = 'S'; // 'F' = Avanzar, 'B' = Retroceder, 'S' = Detener
uint8_t pasoMotor1 = 0;
uint8_t pasoMotor2 = 0;
unsigned long ultimoPasoUs = 0;

int distanciaActual = SIN_ECO;
int ultimaDistanciaPantalla = -1;
char ultimoMovimientoPantalla = '\0';
bool ultimoObstaculoPantalla = false;

unsigned long ultimaLecturaSensor = 0;
unsigned long ultimoEnvioBt = 0;
unsigned long ultimoCambioBuzzer = 0;

bool obstaculoDetectado = false;
bool buzzerEncendido = false;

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

void serviceMotores() {
  if (movimiento == 'S') {
    return;
  }
  if (movimiento == 'B' && obstaculoDetectado) {
    return;
  }

  unsigned long ahoraUs = micros();
  if (ahoraUs - ultimoPasoUs < INTERVALO_PASO_US) {
    return;
  }
  ultimoPasoUs = ahoraUs;

  int8_t dirBase = (movimiento == 'F') ? 1 : -1;
  int8_t dir1 = dirBase * SENTIDO_MOTOR1;
  int8_t dir2 = dirBase * SENTIDO_MOTOR2;

  pasoMotor1 = (uint8_t)((pasoMotor1 + (dir1 > 0 ? 1 : 3)) & 0x03);
  pasoMotor2 = (uint8_t)((pasoMotor2 + (dir2 > 0 ? 1 : 3)) & 0x03);

  aplicarPasoMotor(M1_PINS, pasoMotor1);
  aplicarPasoMotor(M2_PINS, pasoMotor2);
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
  lcdEnviarByteI2C(valor | LCD_LUZ);
  lcdI2CDetener();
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
      obstaculoDetectado == ultimoObstaculoPantalla) {
    return;
  }

  ultimaDistanciaPantalla = distanciaActual;
  ultimoMovimientoPantalla = movimiento;
  ultimoObstaculoPantalla = obstaculoDetectado;

  char linea1[17];
  if (distanciaActual == SIN_ECO) {
    snprintf(linea1, sizeof(linea1), "Dist: --- cm    ");
  } else {
    snprintf(linea1, sizeof(linea1), "Dist:%3d cm     ", distanciaActual);
  }

  const char *linea2 = "Detenido        ";
  if (obstaculoDetectado && movimiento == 'B') {
    linea2 = "OBSTACULO <=20cm";
  } else if (movimiento == 'F') {
    linea2 = "Avanzando (F)   ";
  } else if (movimiento == 'B') {
    linea2 = "Retrocediendo(B)";
  }

  lcdCursor(0, 0);
  lcdTexto(linea1);
  lcdCursor(0, 1);
  lcdTexto(linea2);
}

// ==========================================
// SENSOR HC-SR04 (NO BLOQUEANTE PARA MOTORES)
// ==========================================
int medirDistancia() {
  serviceMotores();

  // Pulso TRIG de 10 us en D6
  digitalWrite(PIN_TRIG, LOW);
  delayMicroseconds(2);
  digitalWrite(PIN_TRIG, HIGH);
  delayMicroseconds(10);
  digitalWrite(PIN_TRIG, LOW);

  // Espera fin de estado HIGH residual en ECHO (D7)
  unsigned long tWait = micros();
  while (digitalRead(PIN_ECHO) == HIGH) {
    serviceMotores();
    if (micros() - tWait >= 2000UL) return SIN_ECO;
  }

  // Espera inicio de pulso ECHO
  tWait = micros();
  while (digitalRead(PIN_ECHO) == LOW) {
    serviceMotores();
    if (micros() - tWait >= 3000UL) return SIN_ECO;
  }

  // Mide duracion del eco (max 24 ms -> ~400 cm)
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
// BUZZER DE REVERSA (PIN D10)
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
      apagarBobinasMotores();
      Serial.println(F("OBSTACULO <= 20 cm: reversa detenida"));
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

// ==========================================
// PROCESAR COMANDOS BLUETOOTH / SERIAL ('F', 'B', 'S')
// ==========================================
void procesarComando(char c) {
  if (c == '\n' || c == '\r' || c == ' ') {
    return;
  }
  if (c >= 'a' && c <= 'z') {
    c = c - 32; // convertir a mayuscula
  }

  if (c == 'F') {
    movimiento = 'F';
    obstaculoDetectado = false;
    apagarBuzzer();
    Serial.println(F("CMD: F (Avanzar)"));
  } else if (c == 'B') {
    movimiento = 'B';
    if (distanciaActual != SIN_ECO && distanciaActual <= UMBRAL_DISTANCIA) {
      obstaculoDetectado = true;
      apagarBobinasMotores();
      Serial.println(F("CMD: B bloqueado por obstaculo <= 20 cm"));
    } else {
      obstaculoDetectado = false;
      Serial.println(F("CMD: B (Retroceder)"));
    }
  } else if (c == 'S') {
    movimiento = 'S';
    obstaculoDetectado = false;
    apagarBobinasMotores();
    apagarBuzzer();
    Serial.println(F("CMD: S (Detener)"));
  }
}

// ==========================================
// SETUP Y LOOP PRINCIPAL
// ==========================================
void setup() {
  Serial.begin(9600);
  Bluetooth.begin(9600);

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

  lcdInicializar();
  lcdCursor(0, 0);
  lcdTexto("VehiculoIoT Listo");
  lcdCursor(0, 1);
  lcdTexto("HC-SR04 + HC-05 ");
  delay(800);

  distanciaActual = medirDistancia();
  actualizarPantalla();

  Serial.println(F("VehiculoIoT listo: M1(2-5) M2(A0-A3) HC-SR04(TRIG D6/ECHO D7) LCD(D8/D9) Buzzer(D10) HC-05(D13/D12)"));
}

void loop() {
  // 1. Atender pasos de motores primero (giro suave sin bloqueos)
  serviceMotores();

  // 2. Leer comandos desde Bluetooth HC-05 ('F', 'B', 'S')
  while (Bluetooth.available() > 0) {
    char c = (char)Bluetooth.read();
    procesarComando(c);
    serviceMotores();
  }

  // 3. Permitir tambien pruebas desde Monitor Serie USB
  while (Serial.available() > 0) {
    char c = (char)Serial.read();
    procesarComando(c);
    serviceMotores();
  }

  unsigned long ahora = millis();

  // 4. Medir distancia con HC-SR04 cada 120 ms
  if (ahora - ultimaLecturaSensor >= INTERVALO_SENSOR_MS) {
    ultimaLecturaSensor = ahora;
    distanciaActual = medirDistancia();
    actualizarBuzzerYSeguridad();
    actualizarPantalla();
  } else if (movimiento == 'B') {
    actualizarBuzzerYSeguridad();
  }

  // 5. Enviar distancia actual a la app Android cada 300 ms (formato "D:<cm>")
  if (ahora - ultimoEnvioBt >= INTERVALO_ENVIO_BT_MS) {
    ultimoEnvioBt = ahora;
    Bluetooth.print(F("D:"));
    Bluetooth.println(distanciaActual);
  }

  serviceMotores();
}
