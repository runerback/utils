/*
 * Step 8 — NVS persistence + GPIO0-hold factory reset. NO reboot anywhere
 * (even factory reset just logs and proceeds into provisioning mode).
 *
 * Adds on top of step 7 (mqtt normal mode):
 *   - factoryResetCheck() runs FIRST in setup(): if GPIO0 is held low for 3s,
 *     NVS is wiped. Done before the camera starts because GPIO0 doubles as the
 *     camera XCLK pin on AI Thinker boards.
 *   - On boot with saved credentials: skips QR provisioning entirely, connects
 *     wifi and goes straight to mqtt normal mode.
 *   - After a successful claim: wifi creds + device creds are persisted to NVS.
 *
 * PASS: provision once; press RST -> boot goes straight to "loaded creds" and
 * mqtt connects without scanning any QR. Hold GPIO0 3s at boot ->
 * "factory reset: NVS wiped" and provisioning mode resumes.
 */
#include <Arduino.h>
#include <WiFi.h>
#include <ESPmDNS.h>
#include <HTTPClient.h>
#include <ArduinoJson.h>
#include <ESP32QRCodeReader.h>
#include <PubSubClient.h>
#include <Preferences.h>

#define FLASH_LED_PIN    4
#define STATUS_LED_PIN   33  // active-low
#define BOOT_BUTTON_PIN  0
#define FACTORY_RESET_MS 3000

#define CLAIM_PATH      "/api/v1/claim"
#define MDNS_SERVICE    "_devprov"
#define MDNS_PROTO      "_tcp"

ESP32QRCodeReader qrReader;
WiFiClient wifiClient;
PubSubClient mqtt(wifiClient);
Preferences prefs;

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

static bool provisioned = false;   // true once we have wifi+device creds
static uint32_t claimAttemptAt = 0;
static uint32_t backoffMs = 2000;

static char statusTopic[64];
static char cmdTopic[64];

// ---------- NVS ----------
static void factoryResetCheck() {
  pinMode(BOOT_BUTTON_PIN, INPUT_PULLUP);
  if (digitalRead(BOOT_BUTTON_PIN) == HIGH) return;  // not held
  Serial.println("gpio0 low at boot — hold 3s to factory reset");
  uint32_t start = millis();
  while (digitalRead(BOOT_BUTTON_PIN) == LOW) {
    if (millis() - start >= FACTORY_RESET_MS) {
      prefs.begin("devcfg", false);
      prefs.clear();
      prefs.end();
      Serial.println("FACTORY RESET: NVS wiped (no reboot — continuing unprovisioned)");
      while (digitalRead(BOOT_BUTTON_PIN) == LOW) delay(50);  // wait release
      return;
    }
    delay(50);
  }
  Serial.println("gpio0 released before 3s — no reset");
}

static bool loadCredentials() {
  prefs.begin("devcfg", true);
  bool ok = prefs.isKey("did") && prefs.isKey("ssid");
  if (ok) {
    creds.deviceId    = prefs.getString("did");
    creds.accessToken = prefs.getString("atok");
    creds.mqttHost    = prefs.getString("mhost");
    creds.mqttPort    = prefs.getInt("mport");
    creds.mqttUser    = prefs.getString("muser");
    creds.mqttPass    = prefs.getString("mpass");
    wifiCreds.ssid    = prefs.getString("ssid");
    wifiCreds.pass    = prefs.getString("wpass");
  }
  prefs.end();
  if (ok) Serial.printf("loaded creds device_id=%s ssid='%s'\n",
                        creds.deviceId.c_str(), wifiCreds.ssid.c_str());
  else Serial.println("no saved creds in NVS");
  return ok;
}

static void saveCredentials() {
  prefs.begin("devcfg", false);
  prefs.putString("did",   creds.deviceId);
  prefs.putString("atok",  creds.accessToken);
  prefs.putString("mhost", creds.mqttHost);
  prefs.putInt("mport",    creds.mqttPort);
  prefs.putString("muser", creds.mqttUser);
  prefs.putString("mpass", creds.mqttPass);
  prefs.putString("ssid",  wifiCreds.ssid);
  prefs.putString("wpass", wifiCreds.pass);
  prefs.end();
  Serial.println("creds saved to NVS");
}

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
  if (!MDNS.begin("esp32cam-prov")) return false;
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
    Serial.printf("mdns fallback: claim qr server %s:%u\n", host.c_str(), port);
  } else {
    Serial.println("no server address");
    return false;
  }

  HTTPClient http;
  String url = "http://" + host + ":" + String(port) + CLAIM_PATH;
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
  if (deserializeJson(respDoc, resp)) return false;
  out.deviceId    = respDoc["device_id"].as<String>();
  out.accessToken = respDoc["access_token"].as<String>();
  out.mqttHost    = respDoc["mqtt_host"].as<String>();
  out.mqttPort    = respDoc["mqtt_port"].as<int>();
  out.mqttUser    = respDoc["mqtt_user"].as<String>();
  out.mqttPass    = respDoc["mqtt_pass"].as<String>();
  return out.deviceId.length() > 0 && out.accessToken.length() > 0;
}

// ---------- mqtt ----------
static void onMqttMessage(char* topic, byte* payload, unsigned int len) {
  Serial.printf("mqtt msg topic=%s payload=%.*s\n", topic, len, (const char*)payload);
}

static void ensureMqtt() {
  if (mqtt.connected()) return;
  mqtt.setServer(creds.mqttHost.c_str(), creds.mqttPort);
  mqtt.setCallback(onMqttMessage);
  String willTopic = String("devices/") + creds.deviceId + "/status";
  if (mqtt.connect(creds.deviceId.c_str(), creds.mqttUser.c_str(), creds.mqttPass.c_str(),
                   willTopic.c_str(), 0, true, "offline")) {
    Serial.println("mqtt connected");
    snprintf(statusTopic, sizeof(statusTopic), "devices/%s/status", creds.deviceId.c_str());
    snprintf(cmdTopic, sizeof(cmdTopic), "devices/%s/cmd", creds.deviceId.c_str());
    mqtt.publish(statusTopic, "online", true);
    mqtt.subscribe(cmdTopic);
    Serial.printf("mqtt pub %s=online, subscribed %s\n", statusTopic, cmdTopic);
  } else {
    Serial.printf("mqtt connect FAILED rc=%d (retrying, NO restart)\n", mqtt.state());
    delay(2000);
  }
}

// ---------- modes ----------
static void runProvisioningMode() {
  QRCodeReaderSetupErr err = qrReader.setup();
  if (err != SETUP_OK) {
    Serial.printf("qr setup FAILED code=%d (NO restart; provisioning blocked)\n", (int)err);
    return;
  }
  qrReader.setDebug(true);
  qrReader.begin();
  qrOk = true;
  Serial.println("provisioning mode: scan wifi QR and claim QR (any order)");
}

void setup() {
  Serial.begin(115200);
  delay(500);
  Serial.println();
  Serial.println("=== BOOT step-8 ===");

  pinMode(FLASH_LED_PIN, OUTPUT);
  pinMode(STATUS_LED_PIN, OUTPUT);
  digitalWrite(FLASH_LED_PIN, LOW);
  digitalWrite(STATUS_LED_PIN, HIGH);

  factoryResetCheck();  // before camera starts (GPIO0 is also camera XCLK)

  provisioned = loadCredentials();
  if (provisioned) {
    haveWifiQr = haveClaimQr = true;  // pretend both QRs already arrived
    connectWiFiBlocking(wifiCreds);
    Serial.println("provisioned boot: skipping QR, going to mqtt mode");
  } else {
    runProvisioningMode();
  }
}

void loop() {
  if (qrOk && !(haveWifiQr && haveClaimQr)) {
    struct QRCodeData qrCodeData;
    if (qrReader.receiveQrCode(&qrCodeData, 100) && qrCodeData.valid) {
      String payload((const char *)qrCodeData.payload, qrCodeData.payloadLen);
      if (!haveWifiQr && parseWifiQr(payload, wifiCreds)) {
        Serial.printf("wifi qr: ssid='%s'\n", wifiCreds.ssid.c_str());
        haveWifiQr = true;
        connectWiFiBlocking(wifiCreds);
      } else if (!haveClaimQr && parseClaimQr(payload, prov)) {
        Serial.printf("claim qr: key='%s'\n", prov.claimKey.c_str());
        haveClaimQr = true;
      } else {
        Serial.printf("decoded (unrecognized): %.*s\n",
                      qrCodeData.payloadLen, (const char *)qrCodeData.payload);
      }
    }
  }

  if (haveWifiQr && haveClaimQr && !provisioned &&
      WiFi.status() == WL_CONNECTED && millis() >= claimAttemptAt) {
    if (tryClaim(prov, creds)) {
      Serial.printf("claim OK device_id=%s\n", creds.deviceId.c_str());
      provisioned = true;
      qrOk = false;
      qrReader.end();
      saveCredentials();
      Serial.println("qr task stopped, creds saved, entering mqtt mode");
    } else {
      Serial.printf("claim FAILED retry in %lus (NO restart)\n", backoffMs / 1000);
      claimAttemptAt = millis() + backoffMs;
      backoffMs = min(backoffMs * 2, (uint32_t)30000);
    }
  }

  if (provisioned) {
    if (WiFi.status() != WL_CONNECTED) {
      connectWiFiBlocking(wifiCreds);
    } else {
      ensureMqtt();
      mqtt.loop();
    }
  }

  uint32_t beatMs = provisioned ? 5000 : 2000;
  if (millis() - lastBeat >= beatMs) {
    lastBeat = millis();
    statusOn = !statusOn;
    digitalWrite(STATUS_LED_PIN, statusOn ? LOW : HIGH);
    Serial.printf("alive uptime=%lus wifi=%s mqtt=%s provisioned=%d heap=%u\n",
                  millis() / 1000,
                  WiFi.status() == WL_CONNECTED ? "up" : "down",
                  mqtt.connected() ? "up" : "down",
                  provisioned, ESP.getFreeHeap());
  }
}
