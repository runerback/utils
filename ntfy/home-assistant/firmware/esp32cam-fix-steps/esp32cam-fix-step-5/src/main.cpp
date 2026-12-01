/*
 * Step 5 — WiFi-QR parse + WiFi connect, backoff retry, NO reboot.
 *
 * Adds on top of step 4 (QR reader):
 *   - Parses standard WiFi sharing QR payloads: WIFI:S:<ssid>;T:WPA;P:<pass>;;
 *     (Android: Settings > Wi-Fi > tap network > Share). Handles the standard
 *     backslash escapes for \ ; , : " in SSID/password.
 *   - On decode: connects to WiFi. Failure path logs + retries with
 *     exponential backoff (2s doubling to 30s cap) — no ESP.restart(), so a
 *     wrong password is visible instead of a reboot loop.
 *   - Heartbeat every 2s: scanning... / connecting... / connected with IP+RSSI.
 *
 * PASS: point the camera at a WiFi share QR -> "wifi qr: ssid=...";
 * "wifi connected ip=... rssi=...". With a wrong-password QR you see
 * "wifi connect FAILED, retry in Ns" lines instead of resets.
 */
#include <Arduino.h>
#include <WiFi.h>
#include <ESP32QRCodeReader.h>

#define FLASH_LED_PIN   4
#define STATUS_LED_PIN  33  // active-low

ESP32QRCodeReader qrReader;

struct WifiCreds {
  String ssid;
  String pass;
};

static uint32_t lastBeat = 0;
static bool statusOn = false;
static bool qrOk = false;
static bool haveWifiQr = false;
static WifiCreds wifiCreds;

static bool wifiConnecting = false;
static uint32_t wifiAttemptAt = 0;
static uint32_t backoffMs = 2000;
static int failCount = 0;

// WIFI:S:..;T:..;P:..;; parser with standard escaping (\ escapes \ ; , : ")
static bool parseWifiQr(const String &text, WifiCreds &out) {
  if (!text.startsWith("WIFI:")) return false;
  String s = text.substring(5);
  String ssid, pass;
  for (int i = 0; i < (int)s.length(); ) {
    // read field name up to ':'
    int colon = s.indexOf(':', i);
    if (colon < 0) break;
    String key = s.substring(i, colon);
    // read value up to unescaped ';'
    String val;
    int j = colon + 1;
    bool endField = false;
    while (j < (int)s.length()) {
      char c = s[j];
      if (c == '\\' && j + 1 < (int)s.length()) { val += s[j + 1]; j += 2; continue; }
      if (c == ';') { endField = true; j++; break; }
      val += c; j++;
    }
    if (key == "S") ssid = val;
    else if (key == "P") pass = val;
    i = j;
    if (endField && j < (int)s.length() && s[j] == ';') break;  // trailing ;;
    if (!endField) break;
  }
  if (ssid.length() == 0) return false;
  out.ssid = ssid;
  out.pass = pass;
  return true;
}

static bool tryConnect(const WifiCreds &c) {
  Serial.printf("wifi connecting to '%s'...\n", c.ssid.c_str());
  WiFi.mode(WIFI_STA);
  WiFi.begin(c.ssid.c_str(), c.pass.c_str());
  uint32_t start = millis();
  while (WiFi.status() != WL_CONNECTED && millis() - start < 20000) {
    delay(250);
  }
  if (WiFi.status() == WL_CONNECTED) {
    Serial.printf("wifi connected ip=%s rssi=%d\n",
                  WiFi.localIP().toString().c_str(), WiFi.RSSI());
    return true;
  }
  Serial.printf("wifi connect FAILED status=%d\n", WiFi.status());
  WiFi.disconnect();
  return false;
}

void setup() {
  Serial.begin(115200);
  delay(500);
  Serial.println();
  Serial.println("=== BOOT step-5 ===");

  pinMode(FLASH_LED_PIN, OUTPUT);
  pinMode(STATUS_LED_PIN, OUTPUT);
  digitalWrite(FLASH_LED_PIN, LOW);
  digitalWrite(STATUS_LED_PIN, HIGH);

  QRCodeReaderSetupErr err = qrReader.setup();
  if (err != SETUP_OK) {
    Serial.printf("qr setup FAILED code=%d (NO restart; wifi path cannot run)\n", (int)err);
    return;
  }
  qrReader.setDebug(true);
  qrReader.begin();
  qrOk = true;
  Serial.println("qr setup OK — scan a WiFi share QR (WIFI:S:..;P:..;;)");
}

void loop() {
  if (qrOk && !haveWifiQr) {
    struct QRCodeData qrCodeData;
    if (qrReader.receiveQrCode(&qrCodeData, 100) && qrCodeData.valid) {
      String payload((const char *)qrCodeData.payload, qrCodeData.payloadLen);
      if (parseWifiQr(payload, wifiCreds)) {
        Serial.printf("wifi qr: ssid='%s' pass len=%d\n",
                      wifiCreds.ssid.c_str(), wifiCreds.pass.length());
        haveWifiQr = true;
        wifiConnecting = true;
        wifiAttemptAt = 0;  // attempt immediately
      } else {
        Serial.printf("decoded (not wifi): %.*s\n",
                      qrCodeData.payloadLen, (const char *)qrCodeData.payload);
      }
    }
  }

  // wifi connect with backoff retry — never reboots
  if (wifiConnecting && millis() >= wifiAttemptAt) {
    if (tryConnect(wifiCreds)) {
      wifiConnecting = false;
      failCount = 0;
    } else {
      failCount++;
      Serial.printf("retry %d in %lus\n", failCount, backoffMs / 1000);
      wifiAttemptAt = millis() + backoffMs;
      backoffMs = min(backoffMs * 2, (uint32_t)30000);
    }
  }

  if (millis() - lastBeat >= 2000) {
    lastBeat = millis();
    statusOn = !statusOn;
    digitalWrite(STATUS_LED_PIN, statusOn ? LOW : HIGH);
    Serial.printf("alive uptime=%lus haveWifiQr=%d wifi=%s heap=%u\n",
                  millis() / 1000, haveWifiQr,
                  WiFi.status() == WL_CONNECTED ? "connected" : "down",
                  ESP.getFreeHeap());
  }
}
