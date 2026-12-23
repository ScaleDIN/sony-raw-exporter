# RAW Exporter: handoff (2026-12-23)

Sony camera app that lets the user pick RAWs on the camera and save them to an iPhone's Photos over the
camera's own Wi-Fi, for editing in Lightroom. Current version: **1.12** (`build/RawExporter.apk`), which gives the RAW histogram
each photo's own black level. It is tested on a PC only, and **not released yet**.
`README.md` covers installing and using it. Latest release:
[v1.11](https://github.com/ScaleDIN/sony-raw-exporter/releases/tag/v1.11).

## Status

Devices: RX100 V, RX1R II, iPhone.

| What | State |
|---|---|
| Hotspot and downloads | Work on the RX100 V |
| On-camera picker, full colour, zoom lever, wheel | Work on the RX100 V |
| "Camera to Photos" iPhone shortcut | Works |
| RX1R II | **Never installed.** Zoom decoding tested on a PC with one sample RAW |
| Histogram and sharpness overlay | Work on the RX100 V; sharpness takes 1.4 s there on 4 cores (1.6) |
| Half-press returns to shooting | Works on the RX100 V, in a second or two. It sends 517 to the app; the `pullingback_key` list Sony's playback registers is set too |
| Burst comparison | Works on the RX100 V (1.11): finding the burst is quick, comparing takes slightly under a second per frame by feel. On a PC, a real 12-shot burst (1/30 s) gave the same winner as an independent check on aligned JPGs, and 16 of 16 simulated bursts were right. Equally sharp frames can differ by up to 20 points by chance. Exposure brackets are left out, confirmed by the user on a camera, using the `ReleaseMode` tag (2 in a burst; `0xB04A` numbers the frames from 1) |
| Focus point | Right on the RX100 V, portrait included. The Flexible Spot size (S/M/L) was searched for in all of Sony's private data on five RX100 V test shots and not found; tag `0x2037` is absent. Deciphered `0x9402` byte `0x8c` was 1 for three of the Flexible Spot shots, 4 for the last one (probably Expanded) and 0 for Wide |
| Uncompressed RAW | Decoding tested on a PC with a converted file, not one from a camera; phone page **untested** |
| Android 2.3 cameras (`LegacyHotspot`) | **Untested**, neither camera should need it |
| Large batches through the shortcut | **Untested** |

## Next steps

1. Tune the sharpness limits if the user reports photos it gets wrong; high-ISO shots are untested.
   On those five shots (ISO 125, f/1.8 to f/2.5) its results matched the 100% view.
2. Get results from the RX1R II. If a button does nothing there, the grid's bottom line shows
   `Unused button: code X / Y` for anything unrecognised; button codes are handled in `MainActivity`.
3. Fix the page's **Setup** text (`assets/index.html`, `#help`). It misses two things the user tripped on:
   the **Receive** box must be set to **Text** (turn on Share Sheet first to unlock it), and it must be
   **Save to Photo Album**, not **Save File**. The release notes cover this until then.
4. Get results for the burst comparison from the RX1R II.
5. Ship 3 with any fixes from 1, 2 and 4 as version 1.13 (`versionCode` 14).

Ideas discussed, not requested: hide already downloaded photos, copy to a PC or NAS over home Wi-Fi.

## Decisions made with the user

- Fn selects; centre opens a photo and toggles 100%; Up cycles the overlays; Down goes to the grid.
- A half-press returns to shooting from every screen, even during a transfer: shooting comes first.
- Zooming in goes to the camera's focus point, else (sharpness view) the sharpest spot, else the middle.
- Play in the grid compares a burst; elsewhere it goes to the grid.
- The sharpness check has no overall score, as it can't compare different scenes fairly.
- The user's own RAWs are private: never commit or upload them.

## Code map

- `src/com/rawexporter/core/`: plain Java, runs on a PC. `PhotoServer` (read-only HTTP), `Catalog` (card
  contents), `PhotoInfo` (ARW/JPG structure, through `HeaderReader`), `RawImage` (sensor decoding), `RawAnalysis` (histogram, sharpness), `BlackLevel` (from
  Sony's scrambled private data), `Burst`
  (finding and ranking bursts), `QrCode`.
- `src/com/rawexporter/`: Android. `MainActivity` (buttons, lifecycle), `PickerView`, `Zoomer`, `ShareView`,
  `Hotspot` with `P2pHotspot` (Android 4.1) and `LegacyHotspot` (2.3).
- `assets/index.html`: the phone page. It has its own RAW decoder in JavaScript, so decoding changes belong
  in both places.
- `stubs/`: compile-time stand-ins for Sony classes, not packaged.

## Things that are easy to break

- **Keep `signing.jks`** (password `android`). Updates signed with another key won't install over this one.
  It is deliberately not in the repository, so it needs its own backup.
- Raise `versionCode` in `AndroidManifest.xml` for each release.
- The camera's screen defaults to 16 levels per colour; `setFullColour` switches it and must switch back.
- Only APIs from Android 2.3 may be used, except in code that runs only on 4.1.
- Black is 800 on the RX100 V and 512 on the RX1R II. Only the histogram uses the real value; the sharpness and burst checks keep
  512 for both, as they were tuned with it.
- `-parameters` in `build.ps1` is needed: the old D8 crashes on newer JDKs' class files without it.
- Sony writes the exact centre as focus point when it has none, so `PhotoInfo.findFocus` only believes a
  centre in the Centre and Spot focus areas. Tags `0x2027` and `0x9402`, meanings from ExifTool's `Sony.pm`.
- The shortcut's name and the `/photo/` address are shared between the page and the user's iPhone.

## Build

The tools were in a temporary folder and may be gone. From `https://dl.google.com/android/repository/`
(Android SDK licence applies):

| File | SHA-1 |
|---|---|
| `efbaa277338195608aa4e3dbd43927e97f60218c.build-tools_r30.0.2-windows.zip` | `b42b77e02b82f242432cd7ffff5cbb92f6888ca7` |
| `android-16_r05.zip` | `12a5ce6235a76bc30f62c26bda1b680e336abd07` |

    .\build.ps1 -BuildTools <unzipped>\android-11 -Platform <unzipped>\android-4.1.2

## Test

Server tests: see README (43 checks). The `java.net.unixdomain` option there works around a fault on this PC.

To see the phone page, add `--serve <folder> [DIR/FILE ...]` to that command, then open
`http://localhost:8080`. It fills the folder with a made-up card; the extra names are "picked on the camera".

Camera screens: `test/screens` has a small imitation of Android's drawing classes that renders them to PNG:

    javac -d build\screens -sourcepath "test\screens;src" test\screens\com\rawexporter\Harness.java test\screens\com\rawexporter\Zoom.java
    java -cp build\screens com.rawexporter.Zoom <card folder> <existing output folder>

`Zoom` needs real RAWs in `<card folder>\DCIM\102MSDCF`: `DSC00001.ARW` (RX100M5), `DSC00002.ARW` (RX1RM2),
and copies of the first as 00003, 00004 and 00005 with the byte at offset 78 set to 6, 8 and 3 (rotation).
The ones used are the public-domain compressed samples for those models on https://raw.pixls.us.
`Overlays <card> <output folder> <count>` renders the histogram and sharpness views the same way and times them.
`Bursts <card> <output folder>` checks the burst view; the card's newest folder must hold just one burst.
The burst score was chosen among about ten on 28 made-up bursts, then checked on 28 others. Adding up contrast, or
judging only the focus area, did clearly worse: a few strong edges moving between the sampled rows decided it.
Simulated shifts must not wrap the picture around: the seam (used in those first tests) distorts the scores.
Bursts read 4 rows per cell (`measureQuick`) where the sharpness view reads 8; the ranking is as good.
The sharpness limits were tuned on those two samples only, and checked against copies blurred by 1 to 4 pixels.
Button handling in `MainActivity` has no automated test.

Based on findings from https://github.com/up209d/open-memories-app-ai (its Wi-Fi activities crash because a
local variable hides the `wifiManager` field) and its decompiled copy of Sony's Smart Remote Control.
