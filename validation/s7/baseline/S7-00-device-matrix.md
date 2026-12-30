# S7.0 dual-device matrix

Status: **defined in S7.0**; actual assignments and results are filled in the
per-device baseline records. The developer connects and operates the devices;
The tester records the commands and analyses the output.

## 1. Devices

| Role | Expected device | Actual device | ADB facts |
|---|---|---|---|
| Phone | OnePlus 13T (`PKX110`) | pending | pending |
| Tablet | OnePlus Pad 2, 16 GB / 512 GB | pending | pending |

Actual model, Android version, API level, screen size/density, RAM and storage
come from ADB. They are never copied from history or product marketing pages.
The serial number is redacted in committed records.

## 2. Instrumentation allocation

The phone runs the **complete** AndroidTest suite. The tablet runs a **key
subset**; it does not repeat the full suite.

| Group | Classes | Phone | Tablet |
|---|---|---|---|
| Core algorithms / pipeline | `DocumentDetectorInstrumentedTest`, `PerspectiveTransformerInstrumentedTest`, `ScanEnhancerInstrumentedTest`, `ScanPipelineInstrumentedTest`, `BitmapOwnershipInstrumentedTest`, `ScanPageSpecCodecInstrumentedTest`, `ScanSessionStoreInstrumentedTest` | full | not assigned |
| Scanner state | `ScannerViewModelInstrumentedTest`, `BitmapLifetimeInstrumentedTest` | full | `ScannerViewModelInstrumentedTest` only |
| Scanner UI | `ScanEditorScreenTest`, `ScannerGridInstrumentedTest` | full | both |
| Main screen / restore | `MainScreenScannerModeTest`, `ScannerRestoreHandshakeTest` | full | both |
| PDF integration | `PdfExportViewModelInstrumentedTest`, `PdfExporterPagesInstrumentedTest` | full | both |
| Ordinary PDF regression | `PdfExporterInstrumentedTest` | full | optional, if time permits |

Static test counts are **not** treated as executed counts. The numbers in the
device report are authoritative.

## 3. Manual matrix

| ID | Scenario | Phone | Tablet | Notes |
|---|---|---|---|---|
| D01 | Portrait / landscape document | yes | yes | Tablet also checks landscape and portrait editor |
| D02 | Slight tilt | yes | optional | Phone primary |
| D03 | Uneven lighting | yes | optional | Phone primary |
| D04 | Shadowed book page | yes | optional | Phone primary |
| D05 | Colour homework / coloured paper | yes | yes | Red/blue text, yellow highlight |
| D06 | Sparse text / low contrast | yes | optional | Synthetic samples first |
| D07 | Pure black / white / gray / noise | yes | optional | Fallback must be visible |
| D08 | Nine-page sequence | yes | yes | Order, progress, stability |
| D09 | Large photo | yes | optional | 8000×6000 synthetic sample |
| D10 | Phone/tablet cross-screen adaptation | yes | yes | Replacement for the removed low-end scenario |
| D11 | Process death / cold start | yes | yes | Spec, confirmation, rotation, enhancement |
| D12 | Force-stop / cold start | yes | yes | Preferences restore; unreadable URI |

### D10 checklist

- Phone portrait editor: crop canvas, four handles, sliders and Apply/Cancel
  fully visible.
- Tablet landscape editor: preview and control column do not overlap; no
  clipped buttons; Dialog respects system bars.
- Tablet portrait editor: same checks.
- `ScannerGrid`: three-column grid remains usable; status text and edit entry
  do not overlap; page numbers and state labels readable.
- Crop handle touch accuracy: hit target is at least 24 dp; a drag near the
  image edge clamps to the image, not the canvas.
- Preview Fit: letterbox/pillarbox mapping is correct; touches outside the
  image do not start a drag.
- Rotation: rotate the activity while the editor draft has uncommitted changes;
  the draft (quad, mode, sliders, rotation) survives.
- System navigation/status bars: editor content is not hidden; Dialog back
  gesture cancels the draft, not the activity.
- Split screen: basic safety only; if the device/OS does not support the
  scenario in practice, record it as not applicable, not as a failure.
- Stylus: if the tablet reports stylus support, verify basic tap and drag on the
  crop handles; pressure/tilt algorithms are out of scope.

## 4. Core manual flow (both devices)

1. Pick images (1, 9, duplicate URI).
2. Switch to Scanner; wait for detection.
3. Confirm a MEDIUM page; try export before confirmation (must be blocked).
4. Open the editor; drag a corner; reject an invalid shape; use full image;
   change mode/sliders; rotate; apply.
5. Export PDF; open it in an external viewer; check order, orientation, crop,
   enhancement.
6. Send the app to the background, kill the process, relaunch; verify restore.
7. Force-stop, relaunch; verify preferences restore and unreadable-URI handling.
8. Switch back to ordinary PDF mode; export a normal PDF.

## 5. Execution order

1. Phone: device facts → APK install → runner smoke → full AndroidTest →
   manual matrix → performance.
2. Tablet: device facts → APK install → runner smoke → key subset → D10 and
   core manual flow → performance.

The phone is completed before the tablet starts, as agreed. Devices may be
connected one at a time.
