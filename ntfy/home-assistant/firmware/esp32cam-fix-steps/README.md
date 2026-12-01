# ESP32-CAM fix steps — incremental debugging ladder

Each `esp32cam-fix-step-N` folder is a **standalone PlatformIO project**. Flash and
test them **in order**. Do not move on until the current step's PASS criteria are
met — each step adds exactly one feature on top of the previous, so the first
failure pinpoints the broken subsystem.

## How to run a step

```bash
cd esp32cam-fix-step-N
~/.platformio/penv/Scripts/pio.exe run -t upload
~/.platformio/penv/Scripts/pio.exe device monitor -b 115200
```

Rules while testing:
- **GPIO0→GND jumper must be REMOVED** after flashing (leftover jumper = silent
  download mode, the prime suspect from FIX-PLAN.md).
- Open the monitor FIRST, then press the board's RST button — UART0 does not
  replay boot logs emitted before the monitor attached.
- Every step prints `=== BOOT step-N ===` as its first line. If you don't see it,
  the step hasn't even started — check the physical boot state, not the code.
- No step ever calls `ESP.restart()`. Failures log and blink instead, so the
  evidence is never wiped.

## Step ladder

| Step | Adds | PASS criteria |
|------|------|----------------|
| 1 | Serial boot marker + 2s heartbeat + `CORE_DEBUG_LEVEL=3` | `=== BOOT step-1 ===` appears, `alive uptime=...` every 2s, no resets in log |
| 2 | Status LED (GPIO33) + flash LED (GPIO4) heartbeat blink, GPIO0 level printed | Red LED toggles every 2s, `gpio0=` matches physical button/jumper state |
| 3 | Camera probe (raw `esp_camera_init`, GRAYSCALE/QVGA) + one test frame | `camera init OK`, `frame NNN bytes`, `psram=yes`. On failure: logs error + blinks, keeps heartbeating (no reboot) |
| 4 | `ESP32QRCodeReader` + `setDebug(true)` + raw decode dump | `qr setup OK` (else exact error code printed), `scanning...` heartbeat, phone-screen QR prints `decoded len=... payload=...` |
| 5 | WiFi-QR (`WIFI:S:..;P:..;;`) parse + connect, backoff retry, no reboot | Point at WiFi share QR → `wifi connected ip=...`. Retries log instead of rebooting |
| 6 | Claim-QR JSON + mDNS `_devprov._tcp` + HTTP POST `/api/v1/claim` | Point at claim QR → prints `device_id`, mqtt credentials from server |
| 7 | MQTT (PubSubClient) status/cmd topics + retained status | `mqtt connected`, server sees `devices/<id>/status = online`, `cmd` messages print |
| 8 | NVS persistence + GPIO0-hold-3s factory reset | Reboot with creds saved → skips provisioning into MQTT mode; hold GPIO0 3s at boot → NVS wiped |
| 9 | NimBLE advertise `ESP32-PROV-XXXXXX` during provisioning | Server discovers device while waiting for QRs; BLE stops after provisioning |

After all steps pass, port the accumulated fixes back into the real
`esp32cam/src` firmware (observability + no-restart failure paths + pinned
platform).

## Notes

- `platform = espressif32@7.1.0` is pinned in every step (FIX-PLAN step 5).
- `-DBOARD_HAS_PSRAM` is set everywhere; step 1 prints `psramFound()` so a
  PSRAM detection problem is visible from the very first run (it is what makes
  the QR reader fail with `SETUP_NO_PSRAM_ERROR` in step 4).
- On AI Thinker ESP32-CAM, **GPIO0 is also the camera XCLK pin**. Steps that
  read GPIO0 as a button (2, 8) do so *before* the camera clock starts.
