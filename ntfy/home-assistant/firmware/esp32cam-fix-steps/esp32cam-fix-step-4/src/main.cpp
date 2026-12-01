/*
 * Step 4 — QR reader with debug on, raw decode dump.
 *
 * Adds on top of step 2 (LED/heartbeat scaffolding):
 *   - ESP32QRCodeReader takes over the camera (step 3's manual probe is
 *     intentionally replaced — the library does its own esp_camera_init with
 *     the same AI Thinker pin map / GRAYSCALE / QVGA / fb_count=1).
 *   - Prints the exact setup() error code (SETUP_NO_PSRAM_ERROR means PSRAM
 *     isn't detected despite -DBOARD_HAS_PSRAM; SETUP_CAMERA_INIT_ERROR means
 *     the sensor didn't answer).
 *   - setDebug(true) so the reader logs from its own task.
 *   - receiveQrCode() polls; every decode is dumped raw (payload may not be
 *     NUL-terminated, so it is printed with explicit length).
 *   - A "scanning... decodes=N" heartbeat every 2s so silence is distinguishable
 *     from "reader dead".
 *
 * PASS: "qr setup OK", "scanning..." heartbeats, and pointing a phone-screen
 * QR at the camera prints "decoded len=... payload=...".
 * If it never decodes: recompile with FRAMESIZE_VGA (see comment below) —
 * QVGA grayscale struggles with phone screens at distance.
 */
#include <Arduino.h>
#include <ESP32QRCodeReader.h>

#define FLASH_LED_PIN   4
#define STATUS_LED_PIN  33  // active-low

// If step 4 runs but never decodes a known-good QR, switch to:
//   ESP32QRCodeReader qrReader(FRAMESIZE_VGA);
ESP32QRCodeReader qrReader;

static uint32_t lastBeat = 0;
static bool statusOn = false;
static uint32_t decodeCount = 0;
static bool qrOk = false;

void setup() {
  Serial.begin(115200);
  delay(500);
  Serial.println();
  Serial.println("=== BOOT step-4 ===");

  pinMode(FLASH_LED_PIN, OUTPUT);
  pinMode(STATUS_LED_PIN, OUTPUT);
  digitalWrite(FLASH_LED_PIN, LOW);
  digitalWrite(STATUS_LED_PIN, HIGH);

  Serial.printf("psramFound=%s\n", psramFound() ? "yes" : "NO");

  QRCodeReaderSetupErr err = qrReader.setup();
  if (err != SETUP_OK) {
    Serial.printf("qr setup FAILED code=%d (%s)\n", (int)err,
                  err == SETUP_NO_PSRAM_ERROR   ? "PSRAM not detected" :
                  err == SETUP_CAMERA_INIT_ERROR ? "camera init error" :
                                                   "unknown");
    Serial.println("continuing with heartbeat only (NO restart)");
    return;
  }
  Serial.println("qr setup OK");
  qrReader.setDebug(true);   // reader logs from its own task
  qrReader.begin();          // start capture+decode task
  qrOk = true;
  Serial.println("step-4: point a QR code at the camera; expect 'decoded ...'");
}

void loop() {
  if (qrOk) {
    struct QRCodeData qrCodeData;
    if (qrReader.receiveQrCode(&qrCodeData, 100)) {
      if (qrCodeData.valid) {
        decodeCount++;
        Serial.printf("decoded len=%d type=%d payload=%.*s\n",
                      qrCodeData.payloadLen, qrCodeData.dataType,
                      qrCodeData.payloadLen, (const char *)qrCodeData.payload);
      } else {
        Serial.println("decoded invalid payload");
      }
    }
  }

  if (millis() - lastBeat >= 2000) {
    lastBeat = millis();
    statusOn = !statusOn;
    digitalWrite(STATUS_LED_PIN, statusOn ? LOW : HIGH);
    Serial.printf("scanning... uptime=%lus qr=%s decodes=%lu heap=%u\n",
                  millis() / 1000, qrOk ? "ok" : "SETUP FAILED",
                  (unsigned long)decodeCount, ESP.getFreeHeap());
  }
}
