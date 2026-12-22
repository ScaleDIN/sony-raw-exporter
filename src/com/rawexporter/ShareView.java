package com.rawexporter;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.view.View;

import com.rawexporter.core.QrCode;

/** Shows the QR codes one at a time (phones struggle with two at once): join the Wi-Fi, then open the page. */
class ShareView extends View {
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private String message = "Starting...";
    private String ssid, password, url;
    private boolean[][] wifiCode, pageCode;
    private int step;

    ShareView(Context context) {
        super(context);
    }

    void showMessage(String message) {
        this.message = message;
        invalidate();
    }

    void showNetwork(String ssid, String password, String url) {
        this.ssid = ssid;
        this.password = password;
        this.url = url;
        wifiCode = QrCode.encode(QrCode.wifi(ssid, password));
        pageCode = QrCode.encode(url);
        message = null;
        invalidate();
    }

    void showStep(int step) {
        this.step = Math.max(0, Math.min(1, step));
        invalidate();
    }

    @Override
    protected void onDraw(Canvas canvas) {
        float unit = getHeight() / 480f, middle = getWidth() / 2f;
        canvas.drawColor(Color.BLACK);
        if (message != null) {
            float y = getHeight() / 2f - 20 * unit;
            for (String line : message.split("\n")) {
                text(canvas, line, middle, y, 26 * unit, Color.WHITE);
                y += 36 * unit;
            }
        } else {
            boolean wifi = step == 0;
            text(canvas, wifi ? "1. Scan to join the Wi-Fi" : "2. Scan to open the page", middle, 34 * unit, 27 * unit, Color.WHITE);
            code(canvas, wifi ? wifiCode : pageCode, middle, 48 * unit, 324 * unit);
            if (wifi) {
                text(canvas, ssid, middle, 399 * unit, 22 * unit, Color.WHITE);
                text(canvas, "Password: " + password, middle, 427 * unit, 22 * unit, Color.WHITE);
            } else {
                text(canvas, url, middle, 410 * unit, 24 * unit, Color.WHITE);
            }
        }
        text(canvas, (message != null ? "" : step == 0 ? "Right: next step    " : "Left: Wi-Fi code    ") + "MENU: back to photos    Delete: exit",
            middle, getHeight() - 11 * unit, 18 * unit, Color.LTGRAY);
    }

    /** Whole pixels per module, on white with the four-module border scanners expect. */
    private void code(Canvas canvas, boolean[][] code, float middle, float top, float size) {
        int module = (int) (size / (code.length + 8));
        int side = module * (code.length + 8);
        int left = (int) (middle - side / 2f), y0 = (int) (top + (size - side) / 2);
        paint.setStyle(Paint.Style.FILL);
        paint.setAntiAlias(false);
        paint.setColor(Color.WHITE);
        canvas.drawRect(left, y0, left + side, y0 + side, paint);
        paint.setColor(Color.BLACK);
        for (int row = 0; row < code.length; row++) {
            for (int column = 0; column < code.length; column++) {
                if (!code[row][column]) continue;
                int x = left + (column + 4) * module, y = y0 + (row + 4) * module;
                canvas.drawRect(x, y, x + module, y + module, paint);
            }
        }
        paint.setAntiAlias(true);
    }

    private void text(Canvas canvas, String text, float x, float y, float size, int color) {
        paint.setColor(color);
        paint.setTextSize(size);
        paint.setTextAlign(Paint.Align.CENTER);
        canvas.drawText(text, x, y, paint);
    }
}
