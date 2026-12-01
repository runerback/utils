/*
 * Step 3 — camera probe (raw esp_camera_init), fault logging, NO restart.
 *
 * Adds on top of step 2:
 *   - esp_camera_init() with the AI Thinker pin map, GRAYSCALE/QVGA/fb_count=1
 *     (the exact config the QR reader library will use in step 4).
 *   - Prints psramFound(), the esp_err from init, and the probed sensor PID.
 *   - Grabs ONE test frame and prints its size, proving capture works.
 *   - On failure: logs the error and blinks the fault pattern on both LEDs for
 *     10s, then KEEPS heartbeating. No ESP.restart() — the dead-box symptom in
 *     the real firmware comes from exactly this path rebooting silently.
 *
 * PASS: "camera init OK", "frame NNN bytes 320x240", psram=yes, heartbeat
 * continues. If init fails, you see WHY in the log instead of a silent box.
 */
#include <Arduino.h>
#include "esp_camera.h"

#define FLASH_LED_PIN   4
#define STATUS_LED_PIN  33  // active-low

// AI Thinker ESP32-CAM pin map
#define PWDN_GPIO_NUM  32
#define RESET_GPIO_NUM -1
#define XCLK_GPIO_NUM  0
#define SIOD_GPIO_NUM  26
#define SIOC_GPIO_NUM  27
#define Y9_GPIO_NUM    35
#define Y8_GPIO_NUM    34
#define Y7_GPIO_NUM    39
#define Y6_GPIO_NUM    36
#define Y5_GPIO_NUM    21
#define Y4_GPIO_NUM    19
#define Y3_GPIO_NUM    18
#define Y2_GPIO_NUM    5
#define VSYNC_GPIO_NUM 25
#define HREF_GPIO_NUM  23
#define PCLK_GPIO_NUM  22

static uint32_t lastBeat = 0;
static bool statusOn = false;
static bool cameraOk = false;

static void blinkFault(uint32_t durationMs) {
  uint32_t start = millis();
  while (millis() - start < durationMs) {
    digitalWrite(STATUS_LED_PIN, LOW);
    digitalWrite(FLASH_LED_PIN, HIGH);
    delay(100);
    digitalWrite(STATUS_LED_PIN, HIGH);
    digitalWrite(FLASH_LED_PIN, LOW);
    delay(100);
  }
}

static bool probeCamera() {
  camera_config_t config;
  config.ledc_channel = LEDC_CHANNEL_0;
  config.ledc_timer   = LEDC_TIMER_0;
  config.pin_d0       = Y2_GPIO_NUM;
  config.pin_d1       = Y3_GPIO_NUM;
  config.pin_d2       = Y4_GPIO_NUM;
  config.pin_d3       = Y5_GPIO_NUM;
  config.pin_d4       = Y6_GPIO_NUM;
  config.pin_d5       = Y7_GPIO_NUM;
  config.pin_d6       = Y8_GPIO_NUM;
  config.pin_d7       = Y9_GPIO_NUM;
  config.pin_xclk     = XCLK_GPIO_NUM;
  config.pin_pclk     = PCLK_GPIO_NUM;
  config.pin_vsync    = VSYNC_GPIO_NUM;
  config.pin_href     = HREF_GPIO_NUM;
  config.pin_sccb_sda = SIOD_GPIO_NUM;
  config.pin_sccb_scl = SIOC_GPIO_NUM;
  config.pin_pwdn     = PWDN_GPIO_NUM;
  config.pin_reset    = RESET_GPIO_NUM;
  config.xclk_freq_hz = 20000000;
  config.pixel_format = PIXFORMAT_GRAYSCALE;
  config.frame_size   = FRAMESIZE_QVGA;
  config.fb_count     = 1;
  config.fb_location  = CAMERA_FB_IN_PSRAM;
  config.grab_mode    = CAMERA_GRAB_WHEN_EMPTY;

  Serial.printf("psramFound=%s\n", psramFound() ? "yes" : "NO (QR reader will fail with SETUP_NO_PSRAM_ERROR)");

  esp_err_t err = esp_camera_init(&config);
  if (err != ESP_OK) {
    Serial.printf("camera init FAILED err=0x%x (%s)\n", err, esp_err_to_name(err));
    return false;
  }
  sensor_t *s = esp_camera_sensor_get();
  Serial.printf("camera init OK sensor pid=0x%x\n", s ? s->id.PID : 0);
  return true;
}

void setup() {
  Serial.begin(115200);
  delay(500);
  Serial.println();
  Serial.println("=== BOOT step-3 ===");

  pinMode(FLASH_LED_PIN, OUTPUT);
  pinMode(STATUS_LED_PIN, OUTPUT);
  digitalWrite(FLASH_LED_PIN, LOW);
  digitalWrite(STATUS_LED_PIN, HIGH);

  cameraOk = probeCamera();

  if (!cameraOk) {
    Serial.println("camera fault: blinking fault pattern 10s, then heartbeat continues (NO restart)");
    blinkFault(10000);
    Serial.println("step-3 heartbeat resumes; camera will NOT be retried this boot");
    return;
  }

  // one test frame proves capture actually works end-to-end
  camera_fb_t *fb = esp_camera_fb_get();
  if (fb) {
    Serial.printf("frame %u bytes %ux%u\n", fb->len, fb->width, fb->height);
    esp_camera_fb_return(fb);
  } else {
    Serial.println("frame grab FAILED (init ok but no frame)");
    cameraOk = false;
  }
}

void loop() {
  if (millis() - lastBeat >= 2000) {
    lastBeat = millis();
    statusOn = !statusOn;
    digitalWrite(STATUS_LED_PIN, statusOn ? LOW : HIGH);
    Serial.printf("alive uptime=%lus camera=%s heap=%u\n",
                  millis() / 1000, cameraOk ? "ok" : "FAULT",
                  ESP.getFreeHeap());
  }
}
