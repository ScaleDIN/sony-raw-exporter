package com.rawexporter;

import android.annotation.TargetApi;
import android.app.Activity;
import android.content.Intent;
import android.graphics.PixelFormat;
import android.os.Bundle;
import android.os.Environment;
import android.util.Log;
import android.view.KeyEvent;
import android.view.MotionEvent;

import com.rawexporter.core.Catalog;
import com.rawexporter.core.PhotoServer;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Two screens: pick photos, then QR codes for the phone. The hotspot and photo server start right
 * away, so they are ready by the time the photos are picked. Leaving the app turns everything off.
 */
public class MainActivity extends Activity implements Hotspot.Listener {
    private static final int PORT = 8080;

    // Sony button scan codes (ScalarInput.ISV_*)
    private static final int KEY_UP = 103, KEY_DOWN = 108, KEY_LEFT = 105, KEY_RIGHT = 106, KEY_ENTER = 232;
    private static final int KEY_HALF_PRESS = 516, KEY_HALF_PRESS_2 = 517, KEY_SHUTTER = 518;
    private static final int KEY_FN = 520, KEY_PLAY = 207;
    private static final int KEY_MENU = 514, KEY_SK1 = 229, KEY_DELETE = 595, KEY_SK2 = 513;
    private static final int ZOOM_TELE = 610, ZOOM_WIDE = 611, RING_CLOCKWISE = 648, RING_BACK = 649;
    // Which of these a wheel or dial sends depends on the model; Sony's playback accepts them all too.
    private static final int WHEEL_NEXT = 522, WHEEL_BACK = 523, DIAL1_NEXT = 525, DIAL1_BACK = 526;
    private static final int DIAL2_NEXT = 528, DIAL2_BACK = 529, DIAL3_NEXT = 635, DIAL3_BACK = 634;

    private final Map<String, Long> picked = new LinkedHashMap<String, Long>();
    private PickerView picker;
    private ShareView share;
    private boolean sharing;
    private int step;
    private Hotspot hotspot;
    private PhotoServer server;
    private boolean failed;
    private int wheelDown; // wheel code whose press was seen, but not its release

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        getWindow().setFormat(PixelFormat.RGBA_8888);
        share = new ShareView(this);
    }

    @Override
    protected void onResume() {
        super.onResume();
        notifyCameraOs();
        setFullColour(true);
        setAutoPowerOff(false);
        failed = false;
        step = 0;
        share.showStep(step);
        Catalog catalog = new Catalog(new File(Environment.getExternalStorageDirectory(), "DCIM"));
        picker = new PickerView(this, catalog, picked);
        picker.onPicked = new Runnable() {
            @Override
            public void run() {
                sendPicks();
            }
        };
        showScreen(false);
        try {
            server = new PhotoServer(catalog, readAsset("index.html"));
            server.setPicked(new ArrayList<String>(picked.keySet()));
            server.start(PORT);
        } catch (IOException e) {
            server = null;
            onError("The photo server could not start:\n" + e.getMessage());
            return;
        }
        hotspot = Hotspot.create(this, this);
        hotspot.start();
    }

    @Override
    protected void onPause() {
        if (hotspot != null) hotspot.stop();
        if (server != null) server.stop();
        picker.release();
        hotspot = null;
        server = null;
        setAutoPowerOff(true);
        setFullColour(false);
        super.onPause();
    }

    private void sendPicks() {
        if (server != null) server.setPicked(new ArrayList<String>(picked.keySet()));
    }

    private void showScreen(boolean sharing) {
        this.sharing = sharing;
        setContentView(sharing ? share : picker);
    }

    @Override
    public void onStatus(String message) {
        if (!failed) share.showMessage(message);
    }

    @Override
    public void onReady(String ssid, String password, String ip) {
        failed = false;
        share.showNetwork(ssid, password, "http://" + ip + ":" + PORT);
    }

    @Override
    public void onPhone(boolean connected) {
        showStep(connected ? 1 : 0);
    }

    @Override
    public void onError(String message) {
        failed = true;
        share.showMessage(message);
    }

    private void showStep(int step) {
        this.step = step;
        share.showStep(step);
    }

    /** 1 for next, -1 for back, 0 if the code isn't a wheel. */
    private static int wheel(int code) {
        switch (code) {
            case WHEEL_NEXT: case DIAL1_NEXT: case DIAL2_NEXT: case DIAL3_NEXT: return 1;
            case WHEEL_BACK: case DIAL1_BACK: case DIAL2_BACK: case DIAL3_BACK: return -1;
            default: return 0;
        }
    }

    private void turn(int direction) {
        if (sharing) showStep(direction > 0 ? 1 : 0);
        else {
            picker.showNote(null);
            picker.move(direction, 0);
        }
    }

    /** Wheels are handled first, as some may send only presses or only releases. */
    @Override
    public boolean dispatchKeyEvent(KeyEvent event) {
        int code = event.getScanCode(), direction = wheel(code);
        if (direction == 0) return super.dispatchKeyEvent(event);
        if (event.getAction() == KeyEvent.ACTION_DOWN) {
            wheelDown = code;
            turn(direction);
        } else {
            if (wheelDown != code) turn(direction);
            wheelDown = 0;
        }
        return true;
    }

    /** In case a wheel arrives as scrolling. */
    @TargetApi(12)
    @Override
    public boolean dispatchGenericMotionEvent(MotionEvent event) {
        if (event.getAction() != MotionEvent.ACTION_SCROLL) return super.dispatchGenericMotionEvent(event);
        float amount = event.getAxisValue(MotionEvent.AXIS_VSCROLL);
        if (amount != 0) turn(amount < 0 ? 1 : -1);
        return true;
    }

    /** Shows what an unknown button sent, so that support for it can be added. */
    private void noteUnknown(int keyCode, KeyEvent event) {
        if (!sharing) picker.showNote("Unused button: code " + event.getScanCode() + " / " + keyCode);
    }

    @Override
    public boolean onKeyDown(int keyCode, KeyEvent event) {
        int code = event.getScanCode();
        picker.showNote(null);
        if (code == KEY_MENU || code == KEY_SK1 || code == KEY_DELETE || code == KEY_SK2)
            return true; // handled on release, so the camera menu doesn't see half a press
        if (code == KEY_HALF_PRESS || code == KEY_HALF_PRESS_2 || code == KEY_SHUTTER) {
            finish(); // in case the camera leaves this to the app
            return true;
        }
        if (sharing) {
            if (code == KEY_LEFT) showStep(0);
            else if (code == KEY_RIGHT) showStep(1);
            else return super.onKeyDown(keyCode, event);
            return true;
        }
        switch (code) {
            case KEY_LEFT: arrow(event, -1, 0); return true;
            case KEY_RIGHT: arrow(event, 1, 0); return true;
            case KEY_UP: arrow(event, 0, -1); return true;
            case KEY_DOWN: arrow(event, 0, 1); return true;
            case ZOOM_TELE: case RING_CLOCKWISE:
                if (event.getRepeatCount() == 0) picker.zoomIn();
                return true;
            case ZOOM_WIDE: case RING_BACK:
                if (event.getRepeatCount() == 0) picker.zoomOut();
                return true;
            case KEY_ENTER:
                if (event.getRepeatCount() == 0) picker.open();
                return true;
            case KEY_FN:
                if (event.getRepeatCount() > 0) return true;
                picker.toggle();
                sendPicks();
                return true;
            case KEY_PLAY:
                if (event.getRepeatCount() > 0) return true;
                if (!picker.isGrid()) picker.showGrid();
                else if (picker.isBurst()) picker.leaveBurst();
                else picker.openBurst(true);
                return true;
            default:
                noteUnknown(keyCode, event);
                return super.onKeyDown(keyCode, event);
        }
    }

    private void arrow(KeyEvent event, int dx, int dy) {
        if (picker.isGrid() || (!picker.isMagnified() && dx != 0)) picker.move(dx, dy);
        else if (event.getRepeatCount() > 0) return;
        else if (picker.isMagnified()) picker.startPanning(dx, dy);
        else if (dy < 0) picker.nextOverlay();
        else picker.showGrid();
    }

    @Override
    public boolean onKeyUp(int keyCode, KeyEvent event) {
        picker.stopPanning();
        switch (event.getScanCode()) {
            case KEY_DELETE: case KEY_SK2:
                finish();
                return true;
            case KEY_MENU: case KEY_SK1:
                showScreen(!sharing);
                return true;
            case KEY_UP: case KEY_DOWN: case KEY_LEFT: case KEY_RIGHT: case KEY_ENTER:
            case KEY_FN: case KEY_PLAY: case KEY_HALF_PRESS: case KEY_HALF_PRESS_2: case KEY_SHUTTER:
            case ZOOM_TELE: case ZOOM_WIDE: case RING_CLOCKWISE: case RING_BACK:
                return true;
            default:
                return super.onKeyUp(keyCode, event);
        }
    }

    private byte[] readAsset(String name) throws IOException {
        InputStream in = getAssets().open(name);
        try {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buffer = new byte[8192];
            int read;
            while ((read = in.read(buffer)) > 0) out.write(buffer, 0, read);
            return out.toByteArray();
        } finally {
            in.close();
        }
    }

    /**
     * Tells the camera which app is in front, and which buttons should take the user back to shooting:
     * the same ones as in Sony's playback. That holds even during a transfer, which can be repeated;
     * a missed photo can't.
     */
    private void notifyCameraOs() {
        Intent intent = new Intent("com.android.server.DAConnectionManagerService.AppInfoReceive");
        intent.putExtra("package_name", getPackageName());
        intent.putExtra("class_name", getClass().getName());
        intent.putExtra("large_category", "CATEGORY_PB");
        intent.putExtra("small_category", "STILL");
        intent.putExtra("pullingback_key", new String[] {"KEY_S1_1", "KEY_S1_2", "KEY_S2", "KEY_MOVREC", "KEY_MODE_DIAL"});
        intent.putExtra("resume_key", new String[0]);
        sendBroadcast(intent);
    }

    /**
     * The camera's screen normally has only 16 levels per colour, which makes photos look posterized.
     * Sony's own playback switches it like this; called by name because it exists only on cameras.
     */
    @SuppressWarnings({"unchecked", "rawtypes"})
    private void setFullColour(boolean full) {
        try {
            Class library = Class.forName("com.sony.scalar.sysutil.didep.Gpelibrary");
            Class type = Class.forName("com.sony.scalar.sysutil.didep.Gpelibrary$GS_FRAMEBUFFER_TYPE");
            library.getMethod("changeFrameBufferPixel", type)
                .invoke(null, Enum.valueOf(type, full ? "ABGR8888" : "RGBA4444"));
        } catch (Exception e) {
            Log.w("RawExporter", "Screen colour depth not changed", e);
        } catch (LinkageError e) {
            Log.w("RawExporter", "Screen colour depth not changed", e);
        }
    }

    private void setAutoPowerOff(boolean enabled) {
        Intent intent = new Intent("com.android.server.DAConnectionManagerService.apo");
        intent.putExtra("apo_info", enabled ? "APO/NORMAL" : "APO/NO");
        sendBroadcast(intent);
    }
}
