/*
 * Step 6 — claim-QR JSON + mDNS discovery + HTTP claim. NO reboot anywhere.
 *
 * Adds on top of step 5 (WiFi QR + connect):
 *   - Also accepts the claim QR: {"claim_key","server_host","server_port"}.
 *     Both QR pieces can arrive in any order (heartbeat shows haveWifi/haveClaim).
 *   - Once both are in hand and WiFi is up: discovers the provisioning server
 *     via mDNS (_devprov._tcp), falls back to server_host from the claim QR,
 *     then POSTs /api/v1/claim with the claim_key.
 *   - Prints the returned device_id / mqtt credentials.
 *   - Claim failures log + retry with backoff — the real firmware's claim-fail
 *     reboot loop is exactly what made the black box undebuggable.
 *
 * PASS: after scanning both QRs, "claim OK device_id=... mqtt=..." appears.
 */
#include <Arduino.h>
#include <WiFi.h>
#include <ESPmDNS.h>
#include <HTTPClient.h>
#include <ArduinoJson.h>
#include <ESP32QRCodeReader.h>

#define FLASH_LED_PIN   4
#define STATUS_LED_PIN  33  // active-low

#define CLAIM_PATH      "/api/v1/claim"
#define MDNS_SERVICE    "_devprov"
#define MDNS_PROTO      "_tcp"

ESP32QRCodeReader qrReader;

struct WifiCreds { String ssid; String pass; };
struct ProvPayload { String claimKey; String serverHost; int serverPort = 0; };
struct DeviceCreds {
  String deviceId;
  String accessToken;
  String mqttHost;
  int    mqttPort = 0;
  String mqttUser;
  String mqttPass;
};

static uint32_t lastBeat = 0;
static bool statusOn = false;
static bool qrOk = false;

static bool haveWifiQr = false;
static bool haveClaimQr = false;
static WifiCreds wifiCreds;
static ProvPayload prov;
static DeviceCreds creds;

static bool claimed = false;
static uint32_t claimAttemptAt = 0;
static uint32_t backoffMs = 2000;
static int failCount = 0;

// ---------- QR parsers ----------
static bool parseWifiQr(const String &text, WifiCreds &out) {
  if (!text.startsWith("WIFI:")) return false;
  String s = text.substring(5);
  String ssid, pass;
  for (int i = 0; i < (int)s.length(); ) {
    int colon = s.indexOf(':', i);
    if (colon < 0) break;
    String key = s.substring(i, colon);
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
    if (endField && j < (int)s.length() && s[j] == ';') break;
    if (!endField) break;
  }
  if (ssid.length() == 0) return false;
  out.ssid = ssid; out.pass = pass;
  return true;
}

static bool parseClaimQr(const String &text, ProvPayload &out) {
  JsonDocument doc;
  if (deserializeJson(doc, text)) return false;
  if (!doc["claim_key"].is<const char*>()) return false;
  out.claimKey = doc["claim_key"].as<String>();
  out.serverHost = doc["server_host"].as<String>();
  out.serverPort = doc["server_port"].as<int>();
  return true;
}

// ---------- wifi ----------
static bool connectWiFiBlocking(const WifiCreds &c) {
  Serial.printf("wifi connecting to '%s'...\n", c.ssid.c_str());
  WiFi.mode(WIFI_STA);
  WiFi.begin(c.ssid.c_str(), c.pass.c_str());
  uint32_t start = millis();
  while (WiFi.status() != WL_CONNECTED && millis() - start < 20000) delay(250);
  if (WiFi.status() == WL_CONNECTED) {
    Serial.printf("wifi connected ip=%s rssi=%d\n",
                  WiFi.localIP().toString().c_str(), WiFi.RSSI());
    return true;
  }
  Serial.printf("wifi FAILED status=%d\n", WiFi.status());
  return false;
}

// ---------- claim ----------
static bool discoverServer(IPAddress &ip, uint16_t &port) {
  Serial.println("mdns query _devprov._tcp ...");
  if (!MDNS.begin("esp32cam-prov")) { Serial.println("mdns begin failed"); return false; }
  int n = MDNS.queryService(MDNS_SERVICE, MDNS_PROTO);
  if (n <= 0) { Serial.println("mdns: no _devprov service found"); return false; }
  ip = MDNS.IP(0);
  port = MDNS.port(0);
  Serial.printf("mdns found %s:%u\n", ip.toString().c_str(), port);
  return true;
}

static bool tryClaim(const ProvPayload &p, DeviceCreds &out) {
  IPAddress ip;
  uint16_t port = 0;
  String host;
  if (discoverServer(ip, port)) {
    host = ip.toString();
  } else if (p.serverHost.length() && p.serverPort > 0) {
    host = p.serverHost;
    port = p.serverPort;
    Serial.printf("mdns fallback: using claim qr server %s:%u\n", host.c_str(), port);
  } else {
    Serial.println("no server address (mdns empty, claim qr has no host)");
    return false;
  }

  HTTPClient http;
  String url = "http://" + host + ":" + String(port) + CLAIM_PATH;
  Serial.printf("POST %s\n", url.c_str());
  http.begin(url);
  http.addHeader("Content-Type", "application/json");
  JsonDocument reqDoc;
  reqDoc["claim_key"] = p.claimKey;
  String body;
  serializeJson(reqDoc, body);
  int code = http.POST(body);
  String resp = http.getString();
  http.end();
  Serial.printf("claim http %d: %s\n", code, resp.c_str());
  if (code != 200) return false;

  JsonDocument respDoc;
  if (deserializeJson(respDoc, resp)) { Serial.println("claim resp not json"); return false; }
  out.deviceId    = respDoc["device_id"].as<String>();
  out.accessToken = respDoc["access_token"].as<String>();
  out.mqttHost    = respDoc["mqtt_host"].as<String>();
  out.mqttPort    = respDoc["mqtt_port"].as<int>();
  out.mqttUser    = respDoc["mqtt_user"].as<String>();
  out.mqttPass    = respDoc["mqtt_pass"].as<String>();
  return out.deviceId.length() > 0 && out.accessToken.length() > 0;
}

void setup() {
  Serial.begin(115200);
  delay(500);
  Serial.println();
  Serial.println("=== BOOT step-6 ===");

  pinMode(FLASH_LED_PIN, OUTPUT);
  pinMode(STATUS_LED_PIN, OUTPUT);
  digitalWrite(FLASH_LED_PIN, LOW);
  digitalWrite(STATUS_LED_PIN, HIGH);

  QRCodeReaderSetupErr err = qrReader.setup();
  if (err != SETUP_OK) {
    Serial.printf("qr setup FAILED code=%d (NO restart)\n", (int)err);
    return;
  }
  qrReader.setDebug(true);
  qrReader.begin();
  qrOk = true;
  Serial.println("qr setup OK — scan wifi QR and claim QR (any order)");
}

void loop() {
  if (qrOk && !(haveWifiQr && haveClaimQr)) {
    struct QRCodeData qrCodeData;
    if (qrReader.receiveQrCode(&qrCodeData, 100) && qrCodeData.valid) {
      String payload((const char *)qrCodeData.payload, qrCodeData.payloadLen);
      if (!haveWifiQr && parseWifiQr(payload, wifiCreds)) {
        Serial.printf("wifi qr: ssid='%s'\n", wifiCreds.ssid.c_str());
        haveWifiQr = true;
        if (connectWiFiBlocking(wifiCreds)) {
          backoffMs = 2000;  // reset backoff for claim phase
        }
      } else if (!haveClaimQr && parseClaimQr(payload, prov)) {
        Serial.printf("claim qr: key='%s' server=%s:%d\n",
                      prov.claimKey.c_str(), prov.serverHost.c_str(), prov.serverPort);
        haveClaimQr = true;
      } else {
        Serial.printf("decoded (unrecognized): %.*s\n",
                      qrCodeData.payloadLen, (const char *)qrCodeData.payload);
      }
    }
  }

  // claim with backoff retry — never reboots
  if (haveWifiQr && haveClaimQr && !claimed &&
      WiFi.status() == WL_CONNECTED && millis() >= claimAttemptAt) {
    if (tryClaim(prov, creds)) {
      Serial.printf("claim OK device_id=%s mqtt=%s:%d user=%s\n",
                    creds.deviceId.c_str(), creds.mqttHost.c_str(),
                    creds.mqttPort, creds.mqttUser.c_str());
      claimed = true;
    } else {
      failCount++;
      Serial.printf("claim FAILED retry %d in %lus (NO restart)\n",
                    failCount, backoffMs / 1000);
      claimAttemptAt = millis() + backoffMs;
      backoffMs = min(backoffMs * 2, (uint32_t)30000);
    }
  }

  if (millis() - lastBeat >= 2000) {
    lastBeat = millis();
    statusOn = !statusOn;
    digitalWrite(STATUS_LED_PIN, statusOn ? LOW : HIGH);
    Serial.printf("scanning... haveWifi=%d haveClaim=%d wifi=%s claimed=%d heap=%u\n",
                  haveWifiQr, haveClaimQr,
                  WiFi.status() == WL_CONNECTED ? "up" : "down",
                  claimed, ESP.getFreeHeap());
  }
}
