# S7-00 tablet baseline — OnePlus Pad 2 (16 GB / 512 GB)

Status: **PLANNED — starts after the phone baseline is complete**
Operator: developer connects/authorises the device; the tester runs the read-only ADB
queries, smoke instrumentation and records the result.

> Do not commit the device serial, IP address, account name or any real photo.
> The serial is written as `<redacted>`.

## 1. Device facts (ADB, not hard-coded)

| Field | Value | Command |
|---|---|---|
| Manufacturer | pending | `getprop ro.product.manufacturer` |
| Model | pending | `getprop ro.product.model` |
| Device | pending | `getprop ro.product.device` |
| Android release | pending | `getprop ro.build.version.release` |
| API level | pending | `getprop ro.build.version.sdk` |
| ABI | pending | `getprop ro.product.cpu.abi` |
| Characteristics | pending | `getprop ro.build.characteristics` |
| Screen size (portrait) | pending | `wm size` |
| Density | pending | `wm density` |
| RAM total | pending | `cat /proc/meminfo` (`MemTotal`) |
| Data storage free/total | pending | `df -h /data` |
| Stylus feature | pending | `pm list features` |
| Serial | `<redacted>` | never committed |

## 2. APK under test

The same APKs as the phone baseline are installed. Their SHA-256 values are
recorded in `S7-00-phone.md`; re-check with `Get-FileHash` if the APK is rebuilt.

## 3. Runner smoke

Same commands as the phone, with the tablet serial. The smoke test is run on the
tablet before the key subset.

| Check | Result |
|---|---|
| `adb devices -l` sees the tablet | pending |
| App APK installs | pending |
| Test APK installs | pending |
| `pm list instrumentation` shows the runner | pending |
| Smoke output ends with `OK (1 test)` | pending |
| App launches in landscape and portrait | pending |

## 4. AndroidTest allocation

The tablet runs the key subset, not the full suite:

- `ScanEditorScreenTest`
- `ScannerGridInstrumentedTest`
- `MainScreenScannerModeTest`
- `ScannerRestoreHandshakeTest`
- `ScannerViewModelInstrumentedTest`
- `PdfExportViewModelInstrumentedTest`
- `PdfExporterPagesInstrumentedTest`

The actual executed count comes from the device test report; static counts are
not treated as executed.

## 5. Manual focus

- D10 cross-screen adaptation (see `S7-00-device-matrix.md`).
- Core manual flow on the tablet: import → scan → MEDIUM confirm → edit → apply
  → export → restore.
- Split screen: basic safety only, optional.
- Stylus: only if the device reports stylus support; basic tap/drag, no
  pressure/tilt algorithm.

## 6. Observations

- Pending phone completion first.

## 7. Sign-off

- S7.0 tablet baseline: **pending**
- Tablet key subset: **not started** (S7.1)
- Production code changes: none
