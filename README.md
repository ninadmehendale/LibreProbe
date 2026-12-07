# LibreProbe

An experimental Android app that tests whether a **FreeStyle Libre 2 Plus** sensor still
*generates fresh glucose measurements* after its official 15-day session has ended, while
the coin cell still has power.

> **Experiment concluded (2026-12-08). Result: negative.** On a Libre 2 Plus the sensor
> locks its memory behind Abbott's authenticated access path: it answers identity commands
> (`GetSystemInfo`, `GetPatchInfo`) but refuses every memory-read command, so a third-party
> app can retrieve **neither fresh nor cached data** without activation keys — and an ended
> sensor cannot be activated. No firmware rewrite is involved or would help. See
> **[FINDINGS.md](FINDINGS.md)** for the full write-up, raw device output, guidance for
> people with a still-live sensor, and notes for future researchers.

> ⚠️ Readings from an expired sensor are **unvalidated**. The app labels them as such and
> will not display a glucose value it cannot actually decode. Do not use any value from
> this app for insulin dosing or any treatment decision.

## How it decides (the honest part)

The request — "does the expired sensor still produce fresh data?" — runs into two facts
about the Libre 2 Plus:

1. **The firmware ends the session, not just the display.** At end-of-life the sensor's
   own firmware moves to a shutdown/ended state and stops taking measurements. The battery
   outlives the session, but an ended sensor generally stops producing new glucose values.
2. **The data is key-gated.** The 1-minute BLE stream is encrypted with per-sensor keys
   created during activation with Abbott's app, and the NFC/FRAM payload on the 2 Plus is
   obfuscated too. A from-scratch app has neither, so it cannot decode an mg/dL value and
   cannot decode the BLE stream.

So LibreProbe does **not** rely on decryption for the core answer. It uses a key-free test
that cannot be faked:

**Double NFC scan + raw-FRAM diff.**
- Tap the sensor → it reads the raw memory (ISO-15693 / `NfcV`) and stores snapshot #1.
- Wait 3–5 minutes, tap the same sensor again → snapshot #2.
- A sensor that is still measuring **must** write new data into its trend region in that
  window. So:
  - bytes changed between scans → **FRESH MEASUREMENT DETECTED [UNVALIDATED]**, with the
    scan-#2 timestamp.
  - bytes identical → **NO FRESH MEASUREMENT** (session ended / shut down).

If fresh data is detected but the payload is encrypted (expected on a 2 Plus), the app says
so plainly instead of inventing a number. On older Libre-1-layout sensors it will also
attempt a raw mg/dL readout, still labeled UNVALIDATED.

**BLE** is a secondary liveness check only: the "BLE liveness check" button scans ~10s for a
still-advertising Abbott/Libre radio. Seeing it means the radio is alive; it does **not**
give a glucose value (keys required).

## What a 2 Plus will most likely show

Most likely **NO FRESH MEASUREMENT** — because the firmware ends the session. That is a
valid, informative result and exactly matches your spec's negative branch. If you ever see
"fresh measurement detected," the sensor is genuinely still writing new data past day 15.

## Getting an APK

The Gradle wrapper is already included, so you have three options:

**A. GitHub Actions (no local setup — easiest).** Push this project to a GitHub repo. The
included `.github/workflows/android.yml` builds a debug APK on GitHub's runners (which have
the Android SDK preinstalled). Open the repo's **Actions** tab → latest run → download the
**LibreProbe-debug-apk** artifact. You can also trigger it manually via "Run workflow".

```bash
cd LibreProbe
git init && git add . && git commit -m "LibreProbe"
git branch -M main
git remote add origin https://github.com/<you>/LibreProbe.git
git push -u origin main
```

**B. Android Studio.** Open the `LibreProbe` folder, let it sync, then
**Build ▸ Build Bundle(s)/APK(s) ▸ Build APK(s)**. The APK lands in
`app/build/outputs/apk/debug/app-debug.apk`.

**C. Command line** (with Android SDK + `ANDROID_HOME` set locally):
```bash
cd LibreProbe
./gradlew assembleDebug
```

Then install the APK on the phone (`adb install app-debug.apk`, or copy it over and open it
with "install from unknown sources" enabled).

## Run

1. Install on a **physical NFC + BLE Android phone** — an emulator can't read the sensor.
2. Grant the Bluetooth permission prompt (for the liveness button).
3. Hold the back of the phone (NFC antenna) against the sensor for scan #1, wait a few
   minutes, tap the same sensor again for scan #2, and read the verdict.

## Notes / limits

- The FRAM block read uses the common Libre layout (43 × 8-byte blocks, read-single-block).
  If a particular sensor returns a different framing, the diff still works because it
  compares whatever raw bytes come back.
- The "state byte" and "elapsed minutes" lines are best-effort Libre-1 field positions and
  may be meaningless on an encrypted 2 Plus — the diff verdict is the reliable signal.
- No part of this activates, resets, or extends a sensor. It only observes.
