/*
 * Step 1 — serial observability only.
 *
 * Proves: the board actually boots (not stuck in flash-download mode), UART0
 * prints, and there is no early boot/brownout loop. Nothing else runs.
 *
 * PASS: "=== BOOT step-1 ===" appears, then an "alive ..." line every 2s,
 * with no "rst:0x..." reset lines repeating in between.
 */
#include <Arduino.h>

static uint32_t lastBeat = 0;

void setup() {
  Serial.begin(115200);
  delay(500);  // settle so the monitor attaches before the marker
  Serial.println();
  Serial.println("=== BOOT step-1 ===");
  Serial.printf("chip rev=%d cpu=%uMHz flash=%uMB psram=%s\n",
                ESP.getChipRevision(),
                ESP.getCpuFreqMHz(),
                ESP.getFlashChipSize() / (1024 * 1024),
                psramFound() ? "yes" : "no");
  Serial.println("step-1: serial heartbeat only. expect a line every 2s.");
}

void loop() {
  if (millis() - lastBeat >= 2000) {
    lastBeat = millis();
    Serial.printf("alive uptime=%lus heap=%u\n",
                  millis() / 1000, ESP.getFreeHeap());
  }
}
