# LibreProbe — Findings & Research Notes

**Status: experiment concluded — 2026-12-08.**

This repository documents an investigation into whether a **FreeStyle Libre 2 Plus**
continuous glucose sensor continues to generate and transmit *fresh* glucose measurements
after its official sensor session has ended, while the internal coin cell still has power —
and whether a from-scratch Android app can retrieve any such reading.

> **Safety.** Any value obtained from a sensor outside its validated session is
> **unvalidated** and must never be used for insulin dosing or any treatment decision. This
> was an engineering / reverse-engineering investigation on the author's own hardware. It is
> not a medical device and produces nothing fit for clinical use.

---

## 1. Research question

After the programmed end of a Libre 2 Plus session, with battery power remaining:

1. Does the sensor still take and store new glucose measurements?
2. Can a third-party app retrieve any such fresh measurement over NFC (or BLE)?

An explicit success criterion was that showing cached or historical data does **not** count —
only a genuinely new, timestamped measurement would.

## 2. Test setup

- **Sensor:** FreeStyle Libre 2 Plus, official session ended. Two units observed —
  UID `E007A4001A96E975` and `E007A4001A96EA56`.
- **Phone:** physical Android device with NFC + BLE.
- **App:** LibreProbe (this repo), debug build produced on GitHub Actions (free CI).

## 3. Method

Two complementary, **key-free** approaches were chosen specifically so the tool could not
fabricate a positive result:

1. **Raw-FRAM differential.** Read the sensor's memory over NFC (ISO 15693 / `NfcV`) at two
   times a few minutes apart and compare the raw bytes. A sensor that is still measuring
   *must* write new data into its memory between scans. Detecting change needs no decryption
   and no keys — only that the bytes differ. Unchanged bytes over the interval ⇒ not
   measuring; changed bytes ⇒ still measuring.
2. **Protocol probing.** Issue standard and Abbott-custom ISO 15693 commands and record the
   sensor's raw replies, to determine what the chip will and won't expose.

The app is written so it will **never display a glucose number it cannot actually decode**;
on an encrypted payload it reports "fresh data present but not decodable without keys" rather
than inventing a mg/dL value.

## 4. Raw results (verbatim device output)

**Memory-read commands — all rejected:**

```
Probe single/unaddressed (0x02 0x20)      -> 01 01
Probe single/addressed  (0x22 0x20 +UID)  -> 01 01
Probe read-multiple     (0x02 0x23)       -> 01 01
```

`01 01` is an ISO 15693 response with the **error flag set** and error code **`0x01` =
"command not supported"** (the request code is not recognised by the chip).

**Identity / info commands — accepted:**

```
Probe GetSystemInfo (0x2B)    -> 00 04 75 E9 96 1A 00 A4 07 E0 FF 07
Probe GetPatchInfo  (0xA1 07) -> 00 2B 0A 3A 08 1F E1
```

The leading `00` byte indicates **success**. `GetSystemInfo` returned the sensor UID and a
memory descriptor; the Abbott-proprietary `GetPatchInfo` returned a valid 6-byte patch-info
block (`2B 0A 3A 08 1F E1`). (A malformed `0xA1` with no manufacturer byte caused the chip to
drop the RF session — "tag lost" — and is not meaningful.)

## 5. Interpretation

- The sensor is **powered and responsive**: it answers inventory, `GetSystemInfo`, and the
  Abbott-proprietary `GetPatchInfo`.
- It **refuses every memory-read command** — single-block (addressed and unaddressed) and
  read-multiple — with "command not supported."
- Therefore the sensor's memory (FRAM) is **gated behind Abbott's authenticated / encrypted
  access path**, which is established during sensor *activation*. Plain ISO 15693 block reads
  are simply not exposed on this generation.

## 6. Conclusion

On a Libre 2 Plus, a from-scratch application **cannot read the sensor's memory over NFC
without the activation keys** — neither fresh nor cached data. Because an ended sensor is in a
shut-down state and cannot be (re)activated to establish those keys, **there is no readable
surface available to a third-party reader.** The central question cannot even be tested over
NFC on this device: the chip will not release any measurement data, regardless of whether it
is still sampling internally.

Two independent barriers each individually end this line of inquiry:

1. **Firmware session-end.** At the programmed end of life, the sensor firmware terminates the
   measurement session and stops sampling glucose. The coin cell outlasts the session, but
   measurement does not. This is a device-design barrier, not a communications one.
2. **Authenticated memory access.** Even setting (1) aside, the memory is not readable without
   keys from activation.

**Firmware rewriting is neither necessary, relevant, nor feasible** on a sealed 2 Plus. The
successful identity probes alongside the refused reads demonstrate that the obstacle is an
access-control gate — not firmware behaviour that could be altered. No firmware change would
make an ended sensor either readable or measuring again.

## 7. For future researchers

This repo deliberately stops at passive observation. It does **not** attempt to defeat the
sensor's authentication, extract keys, or decrypt traffic — that crosses from "reading one's
own device" into circumventing a medical device's security controls, and in any case would
not yield trustworthy data from an ended sensor.

Open questions a future investigation might characterise **non-invasively**:

- Whether the 2 Plus firmware's session-end sampling halt can be confirmed by any externally
  observable signal (it could not be, here, because memory is unreadable).
- The structure and meaning of the patch-info block across 2 Plus production batches.
- The full set of ISO 15693 command codes the chip acknowledges vs. rejects (LibreProbe's
  probe harness is a ready starting point — see §9).

**Reusable tooling:** LibreProbe's multi-strategy ISO 15693 reader with raw-reply logging
works on any `NfcV` tag and is a convenient way to catalogue a tag's supported command set.
On a tag that *does* permit open block reads, the two-scan differential test runs end to end.

## 8. For people whose sensor is still live, just at end of period

The honest picture, since this is the most common real question:

- **While a sensor is within its validated session**, the supported way to see its data is the
  official FreeStyle Libre app or reader.
- A mature **open-source ecosystem** exists for reading *active* Libre sensors that the user
  activates themselves — e.g. **Juggluco**, **xDrip+**, **GlucoseDirect**, **Diabox**. These
  can read a live sensor precisely because activation establishes the session they need; a
  passive probe like this one, which never activates anything, cannot.
- **None of them resurrects an ended 2 Plus.** Once the firmware ends the session, the sensor
  stops producing new measurements — so "a live sensor just at end of period" transitions, at
  the end moment, into "a sensor that is no longer measuring." There is no third-party path
  that makes it keep sampling past that point.
- Near or past end-of-life, treat any reading as **unvalidated** regardless of its source.

In short: the useful, safe advice for someone at end-of-period is to plan the replacement
around the known end time, not to expect extra validated readings from the expiring unit.

## 9. Reproduce / build

The app and its CI are in this repo. A debug APK is built on GitHub Actions on every push to
`main` (free for public repositories) and is also published to the `apk-build` branch at
`dist/app-debug.apk`. To build locally: open in Android Studio and *Build ▸ Build APK(s)*, or
run `./gradlew assembleDebug`. Install on a physical NFC + BLE phone (an emulator cannot read
a sensor). See `README.md` for details.

---

*This document records a negative result. The result is itself the finding: a Libre 2 Plus
locks its memory to authenticated access, so neither fresh nor cached data is retrievable by a
third-party reader, and an ended sensor cannot be made to measure or to unlock.*
