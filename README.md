# RAW Exporter

A Sony camera app that turns the camera into a Wi-Fi hotspot and serves the photos on its card,
including original `.ARW` files, to any phone browser. It is read-only: it cannot change or delete
photos. Aimed at the RX100 V (DSC-RX100M5) and RX1R II (DSC-RX1RM2).

**Status:** works on an RX100 V with an iPhone, including saving to Photos. Not yet tried on an RX1R II.
The sharpness check was tuned on two sample photos only, and the burst comparison
checked with one real burst and simulated ones. See HANDOFF.md for details.

## Install

Installing unofficial apps is at your own risk. Back up the card and charge the battery first.

1. Get `pmca-gui` from https://github.com/ma1co/Sony-PMCA-RE/releases/latest
2. On the camera, set USB Connection to MTP or Mass Storage, then connect it to the PC.
3. In `pmca-gui`, open **Install app**, choose `build\RawExporter.apk` and install it.

## Use

1. Open **RAW Exporter** from the camera's Application List and pick photos: arrows or wheel to move,
   Fn to select. A shot taken as RAW+JPEG appears once, as the RAW.
   The centre button opens the whole photo, then switches between that and 100%. Down goes back to the grid.
   The zoom lever or lens ring also zooms in, and zooms out through 50%, 25%, the whole photo and the grid.
   While magnified, the arrows move around (hold to keep moving) and the wheel shows the same spot in the
   next photo.
   In the whole-photo view, Up cycles through two checks made on the RAW data itself:
   - **Histogram** of red, green and blue, with the percentage of each that is clipped beyond recovery.
   - **Sharpness**: sharp areas in orange, the sharpest spot framed in white. It can miss fine low-contrast detail or, now and then, mark a stray spot. A
     smooth surface at the focus point has no detail to judge, so it won't count as sharp.

   Shots taken at most a second apart are marked **burst** in the grid. On one of them, press Play (or Up three
   times in the whole-photo view) to compare the burst: the sharpest comes first and is selected, unless you
   had already selected one of them. The percentages only compare shots within that burst, and small differences
   (under about 20) mean little. They judge the whole
   picture, which suits camera shake; if your subject moved, check it at 100%, where the wheel shows the same
   spot in the next frame. Play again, or zooming out, goes back to all photos. Needs RAW files.

   Green corners mark the camera's own focus point, here and in the phone page's preview.
   Zooming in from the whole photo goes to the focus point. If the camera didn't record one, it goes to the
   sharpest spot when the sharpness view is on, or else to the middle.
2. Press **MENU**. Scan the first QR code with the phone's camera to join the Wi-Fi, then the second to
   open the page. It moves to the second by itself once the phone joins, or press right.
   If the phone says there is no internet, stay connected. If the page won't load, turn off mobile data.
3. The page opens with your picks already selected:
   - **Photos** (iPhone and iPad): saves them all to Photos. Tap **Setup** once first, to make the
     shortcut it needs.
   - **Download**: one photo downloads as is; several arrive as one zip (4 GB at most).
4. You can also browse from the phone: choose a folder, tap a picture to view it, swipe for the next or
   previous one, and double-tap for 100% (one photo pixel per screen pixel).
5. Half-press the shutter at any time to go back to shooting, or press Delete to exit. Either turns the hotspot
   off and stops a transfer that is still running. MENU goes back to picking.

Anyone with the Wi-Fi password can see the photos while the app is open. Auto power-off is disabled
until you exit.

## Camera looks

[CAMERA-LOOKS.md](CAMERA-LOOKS.md) has settings for the cameras' own menus that imitate Sony's newer Creative Looks.

## Build

    .\build.ps1 -BuildTools <build-tools 30.0.2 folder> -Platform <android-16 platform folder>

Keep `signing.jks`, which the first build creates: updates must be signed with the same key.

## Test the server on a PC

    javac -d build\test src\com\rawexporter\core\*.java test\ServerTest.java
    java "-Djdk.net.unixdomain.tmpdir=C:/Users/Public" -cp build\test ServerTest

## License

MIT, see [LICENSE](LICENSE). Not affiliated with or endorsed by Sony.
