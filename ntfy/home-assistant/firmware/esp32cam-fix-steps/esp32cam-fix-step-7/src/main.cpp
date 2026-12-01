/*
 * Step 7 — MQTT normal mode (PubSubClient). NO reboot anywhere.
 *
 * Adds on top of step 6 (claim flow):
 *   - After claim succeeds: the QR task is stopped (qrReader.end()), and the
 *     device enters normal mode over MQTT.
 *   - Connects with the claimed mqtt_user/mqtt_pass, publishes retained
 *     "online" to devices/<id>/status, subscribes to devices/<id>/cmd, prints
 *     every incoming message.
 *   - ensureMqtt() reconnects on drop instead of rebooting; heartbeat every 5s
 *     prints uptime + wifi + mqtt state.
 *
 * PASS: "mqtt connected" appears, the server sees
 * devices/<id>/status = online (retained), and publishing to
 * devices/<id>/cmd prints "mqtt msg ..." on the serial log.
 */
#include <Arduino.h>
#include <WiFi.h>
#include <ESPmDNS.h>
#include <HTTPClient.h>
#include <ArduinoJson.h>
#include <ESP32QRCodeReader.h>
#include <PubSubClient.h>

#define FLASH_LED_PIN   4
#define STATUS_LED_PIN  33  // active-low

#define CLAIM_PATH      "/api/v1/claim"
#define MDNS_SERVICE    "_devprov"
#define MDNS_PROTO      "_tcp"

ESP32QRCodeReader qrReader;
WiFiClient wifiClient;
PubSubClient mqtt(wifiClient);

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

static char statusTopic[64];
static char cmdTopic[64];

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

static void mqttPublish(const char* topic, const char* payload, bool retained) {
  mqtt.publish(topic, payload, retained);
  Serial.printf("mqtt pub %s = %s (retained=%d)\n", topic, payload, retained);
}

static void ensureMqtt() {
  if (mqtt.connected()) return;
  Serial.printf("mqtt connecting to %s:%d ...\n", creds.mqttHost.c_str(), creds.mqttPort);
  mqtt.setServer(creds.mqttHost.c_str(), creds.mqttPort);
  mqtt.setCallback(onMqttMessage);
  // client id from device id; LWT so the server sees "offline" on drop
  String willTopic = String("devices/") + creds.deviceId + "/status";
  if (mqtt.connect(creds.deviceId.c_str(), creds.mqttUser.c_str(), creds.mqttPass.c_str(),
                   willTopic.c_str(), 0, true, "offline")) {
    Serial.println("mqtt connected");
    snprintf(statusTopic, sizeof(statusTopic), "devices/%s/status", creds.deviceId.c_str());
    snprintf(cmdTopic, sizeof(cmdTopic), "devices/%s/cmd", creds.deviceId.c_str());
    mqttPublish(statusTopic, "online", true);
    mqtt.subscribe(cmdTopic);
    Serial.printf("mqtt subscribed %s\n", cmdTopic);
  } else {
    Serial.printf("mqtt connect FAILED rc=%d (retrying, NO restart)\n", mqtt.state());
    delay(2000);
  }
}

void setup() {
  Serial.begin(115200);
  delay(500);
  Serial.println();
  Serial.println("=== BOOT step-7 ===");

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

  if (haveWifiQr && haveClaimQr && !claimed &&
      WiFi.status() == WL_CONNECTED && millis() >= claimAttemptAt) {
    if (tryClaim(prov, creds)) {
      Serial.printf("claim OK device_id=%s\n", creds.deviceId.c_str());
      claimed = true;
      qrOk = false;
      qrReader.end();  // stop camera/decode task before normal mode
      Serial.println("qr task stopped, entering normal mqtt mode");
    } else {
      Serial.printf("claim FAILED retry in %lus (NO restart)\n", backoffMs / 1000);
      claimAttemptAt = millis() + backoffMs;
      backoffMs = min(backoffMs * 2, (uint32_t)30000);
    }
  }

  if (claimed) {
    if (WiFi.status() != WL_CONNECTED) {
      connectWiFiBlocking(wifiCreds);  // reconnect, never reboot
    } else {
      ensureMqtt();
      mqtt.loop();
    }
  }

  uint32_t beatMs = claimed ? 5000 : 2000;
  if (millis() - lastBeat >= beatMs) {
    lastBeat = millis();
    statusOn = !statusOn;
    digitalWrite(STATUS_LED_PIN, statusOn ? LOW : HIGH);
    Serial.printf("alive uptime=%lus wifi=%s mqtt=%s claimed=%d heap=%u\n",
                  millis() / 1000,
                  WiFi.status() == WL_CONNECTED ? "up" : "down",
                  mqtt.connected() ? "up" : "down",
                  claimed, ESP.getFreeHeap());
  }
}
