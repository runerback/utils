/*
 * Step 2 — physical I/O: LEDs + GPIO0 level visibility.
 *
 * Adds on top of step 1:
 *   - Status LED (GPIO33, red, active-low) toggles on every heartbeat.
 *   - Flash LED (GPIO4, bright white) gives a short pulse once at boot.
 *   - GPIO0 level is printed at boot and on every heartbeat, so a leftover
 *     GPIO0->GND jumper (flash-download mode suspect) or a stuck BOOT button
 *     is visible in the log.
 *
 * Note: GPIO0 is also the camera XCLK pin, but no camera runs yet, so reading
 * it as a button input here is safe.
 *
 * PASS: red LED blinks every 2s; "gpio0=1" idle, "gpio0=0" while BOOT pressed.
 */
#include <Arduino.h>

#define FLASH_LED_PIN   4
#define STATUS_LED_PIN  33  // active-low
#define BOOT_BUTTON_PIN 0

static uint32_t lastBeat = 0;
static bool statusOn = false;

void setup() {
  Serial.begin(115200);
  delay(500);
  Serial.println();
  Serial.println("=== BOOT step-2 ===");

  pinMode(FLASH_LED_PIN, OUTPUT);
  pinMode(STATUS_LED_PIN, OUTPUT);
  digitalWrite(FLASH_LED_PIN, LOW);
  digitalWrite(STATUS_LED_PIN, HIGH);  // off (active-low)

  pinMode(BOOT_BUTTON_PIN, INPUT_PULLUP);
  Serial.printf("boot gpio0=%d (0 = button held or jumper to GND still on!)\n",
                digitalRead(BOOT_BUTTON_PIN));

  // one short flash pulse so we can see GPIO4 works without blinding anyone
  digitalWrite(FLASH_LED_PIN, HIGH);
  delay(100);
  digitalWrite(FLASH_LED_PIN, LOW);

  Serial.println("step-2: status LED should toggle every 2s.");
}

void loop() {
  if (millis() - lastBeat >= 2000) {
    lastBeat = millis();
    statusOn = !statusOn;
    digitalWrite(STATUS_LED_PIN, statusOn ? LOW : HIGH);
    Serial.printf("alive uptime=%lus gpio0=%d heap=%u\n",
                  millis() / 1000, digitalRead(BOOT_BUTTON_PIN),
                  ESP.getFreeHeap());
  }
}
