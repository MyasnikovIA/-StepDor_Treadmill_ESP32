#include <BluetoothSerial.h>
#include <Preferences.h>

BluetoothSerial SerialBT;
Preferences prefs;

// ===== настройки (те же) =====
volatile int      sensorPin   = 4;
volatile uint32_t bladesCount = 19;
volatile float    diameterCm  = 1.5f;
volatile uint32_t debounceUs  = 200;
volatile uint32_t totalPulses = 0;

volatile uint32_t pulseCount = 0;
volatile uint32_t lastPulseTimeUs = 0;
portMUX_TYPE mux = portMUX_INITIALIZER_UNLOCKED;
uint32_t lastCalcTime = 0;

void IRAM_ATTR onPulse() {
  uint32_t now = micros();
  portENTER_CRITICAL_ISR(&mux);
  if (now - lastPulseTimeUs > debounceUs) {
    pulseCount++;
    lastPulseTimeUs = now;
  }
  portEXIT_CRITICAL_ISR(&mux);
}

void loadParams() {
  prefs.begin("windsensor", true);
  sensorPin   = prefs.getInt("pin", 4);
  bladesCount = prefs.getUInt("blades", 4);
  diameterCm  = prefs.getFloat("diam", 5.0f);
  debounceUs  = prefs.getUInt("deb", 2000);
  totalPulses = prefs.getUInt("pulses", 0);
  prefs.end();
  if (bladesCount < 1) bladesCount = 1;
  if (diameterCm < 0.1f) diameterCm = 0.1f;
}

void saveParams() {
  prefs.begin("windsensor", false);
  prefs.putInt("pin", sensorPin);
  prefs.putUInt("blades", bladesCount);
  prefs.putFloat("diam", diameterCm);
  prefs.putUInt("deb", debounceUs);
  prefs.putUInt("pulses", totalPulses);
  prefs.end();
}

void attachSensorPin(int pin) {
  detachInterrupt(digitalPinToInterrupt(sensorPin));
  sensorPin = pin;
  pinMode(sensorPin, INPUT_PULLUP);
  attachInterrupt(digitalPinToInterrupt(sensorPin), onPulse, FALLING);
}

void parseConfig(String cmd) {
  cmd.trim();
  if (cmd == "GETCFG") {
    SerialBT.println("B=" + String(bladesCount)
            + ";D=" + String(diameterCm, 2)
            + ";U=" + String(debounceUs)
            + ";P=" + String(sensorPin) + ";");
    return;
  }
  int b = bladesCount, p = sensorPin;
  float d = diameterCm;
  uint32_t u = debounceUs;
  int reset = 0;
  int start = 0;
  while (start < cmd.length()) {
    int sep = cmd.indexOf(';', start);
    if (sep == -1) sep = cmd.length();
    String part = cmd.substring(start, sep);
    part.trim();
    int eq = part.indexOf('=');
    if (eq > 0) {
      String k = part.substring(0, eq); k.trim();
      String v = part.substring(eq + 1); v.trim();
      if (k == "B") b = v.toInt();
      else if (k == "D") d = v.toFloat();
      else if (k == "U") u = (uint32_t)v.toInt();
      else if (k == "P") p = v.toInt();
      else if (k == "R") reset = v.toInt();
    }
    start = sep + 1;
  }
  //if (b >= 1 && b <= 364) bladesCount = b;
  if (b >= 1) bladesCount = b;
  //if (d >= 0.5f && d <= 500.0f) diameterCm = d;
  if (d >= 0.5f) diameterCm = d;
  // if (u >= 100 && u <= 50000) debounceUs = u;
  if (u >= 100 ) debounceUs = u;
  if (p >= 0 && p <= 33 && p != sensorPin) attachSensorPin(p);
  if (reset == 1) {
    portENTER_CRITICAL(&mux);
    pulseCount = 0;
    totalPulses = 0;
    portEXIT_CRITICAL(&mux);
  }
  saveParams();
  // ответ — тот же формат, что у GETCFG, чтобы Java-сторона подтвердила запись
  SerialBT.println("B=" + String(bladesCount)
          + ";D=" + String(diameterCm, 2)
          + ";U=" + String(debounceUs)
          + ";P=" + String(sensorPin) + ";");
}

void setup() {
  Serial.begin(115200);
  delay(200);
  loadParams();
  attachSensorPin(sensorPin);

  SerialBT.begin("Wind_Sensor_ESP32_V2");
  Serial.println("BT Classic SPP ready");
  lastCalcTime = millis();
}

void loop() {
  uint32_t nowMs = millis();
  if (nowMs - lastCalcTime >= 250) {
    uint32_t cur;
    portENTER_CRITICAL(&mux);
    cur = pulseCount;
    pulseCount = 0;
    portEXIT_CRITICAL(&mux);
    totalPulses += cur;

    uint32_t interval = nowMs - lastCalcTime;
    float circCm = 3.14159265f * diameterCm;
    float rpm = ((float)cur / (float)bladesCount) * (60000.0f / (float)interval);
    float speedMs = (rpm / 60.0f) * (circCm / 100.0f);
    float speedKmh = speedMs * 3.6f;
    float distM = ((float)totalPulses / (float)bladesCount) * (circCm / 100.0f);

    char msg[128];
    snprintf(msg, sizeof(msg),
             "RPM=%.1f;SPD=%.3f;KMH=%.2f;DIST=%.3f;PULSES=%lu",
             rpm, speedMs, speedKmh, distM, (unsigned long)totalPulses);
    SerialBT.println(msg);
    lastCalcTime = nowMs;
  }

  if (SerialBT.available()) {
    String line = SerialBT.readStringUntil('\n');
    if (line.length() > 0) parseConfig(line);
  }
}
