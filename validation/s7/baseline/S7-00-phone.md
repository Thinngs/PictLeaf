# S7-00 phone baseline — OnePlus 13T (PKX110)

Status: **Template — pending verification**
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
| Screen size | pending | `wm size` |
| Density | pending | `wm density` |
| RAM total | pending | `cat /proc/meminfo` (`MemTotal`) |
| Data storage free/total | pending | `df -h /data` |
| Stylus feature | pending | `pm list features` |
| Serial | `<redacted>` | never committed |

## 2. APK under test

Build both APKs from the same revision and record their SHA-256 hashes.

| APK | Package | Hash (SHA-256) |
|---|---|---|
| `app/build/outputs/apk/debug/app-debug.apk` | `com.eidric.imagetopdf` | pending |
| `app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk` | `com.eidric.imagetopdf.test` | pending |

App manifest facts (static `aapt2 dump badging`):

- `minSdkVersion 26`, `targetSdkVersion 37`, `compileSdkVersion 37`.
- Test instrumentation:
  `androidx.test.runner.AndroidJUnitRunner`,
  `targetPackage=com.eidric.imagetopdf`.

## 3. Runner smoke

Commands (replace `<serial>` with the serial from `adb devices -l`):

```powershell
adb -s <serial> install -r app\build\outputs\apk\debug\app-debug.apk
adb -s <serial> install -r app\build\outputs\apk\androidTest\debug\app-debug-androidTest.apk
adb -s <serial> shell pm list instrumentation
adb -s <serial> shell am instrument -w `
  -e class com.eidric.imagetopdf.ExampleInstrumentedTest `
  com.eidric.imagetopdf.test/androidx.test.runner.AndroidJUnitRunner
```

| Check | Result |
|---|---|
| `adb devices -l` sees the phone | pending |
| App APK installs | pending |
| Test APK installs | pending |
| `pm list instrumentation` shows the runner | pending |
| Smoke output ends with `OK (1 test)` | pending |
| App launches without crash | pending |

Paste the relevant, redacted output here. Raw logs go to `baseline/raw/`
(gitignored).

## 4. Corpus

- `validation/s7/manifest.json` lists the synthetic samples and hashes.
- `validation/s7/calibration_card_A4.pdf` is printed at 100% / actual size.
- Real photos (if any) stay local and are never committed.
- The quality methods and hard gates are in
  `validation/s7/quality-methods.md`.

## 5. AndroidTest

Not run in S7.0. This record only covers the single `ExampleInstrumentedTest`
smoke check. The full 251-item suite is S7.1.

## 6. Observations

- Pending device connection.

## 7. Sign-off

- S7.0 phone baseline: **pending**
- Full AndroidTest: **not started** (S7.1)
- Production code changes: none
