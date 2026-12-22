package com.rawexporter;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.BitmapRegionDecoder;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Rect;
import android.graphics.RectF;
import android.os.Handler;

import com.rawexporter.core.PhotoInfo;
import com.rawexporter.core.RawImage;

import java.io.File;
import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ExecutorService;

/**
 * Magnified view of one photo. Shows the preview at once, then replaces it with tiles of real
 * pixels, nearest to the middle of the screen first. Scale is photo pixels per screen pixel: 1, 2 or 4.
 */
class Zoomer {
    private static final int TILE = 256, KEEP = 24;

    final int width, height; // of the photo as stored, before rotation
    private final File file;
    private final PhotoInfo info;
    private final Bitmap preview;
    private final boolean jpg;
    private final ExecutorService loader;
    private final Handler handler;
    private final Runnable redraw;
    private final Map<Long, Bitmap> tiles = new LinkedHashMap<Long, Bitmap>(KEEP, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<Long, Bitmap> eldest) {
            return size() > KEEP;
        }
    };
    private boolean busy;
    private volatile boolean closed;
    // Used on the loader thread only:
    private RawImage raw;
    private BitmapRegionDecoder decoder;

    Zoomer(File file, PhotoInfo info, Bitmap preview, boolean jpg, int width, int height,
           ExecutorService loader, Handler handler, Runnable redraw) {
        this.file = file;
        this.info = info;
        this.preview = preview;
        this.jpg = jpg;
        this.width = width;
        this.height = height;
        this.loader = loader;
        this.handler = handler;
        this.redraw = redraw;
    }

    void close() {
        closed = true;
        loader.execute(new Runnable() {
            @Override
            public void run() {
                try {
                    if (raw != null) raw.close();
                } catch (IOException e) {
                    // only read from
                }
                if (decoder != null) decoder.recycle();
                raw = null;
                decoder = null;
            }
        });
    }

    /** False if only the enlarged preview can be shown. */
    boolean hasDetail() {
        return jpg || info.raw != null;
    }

    /** Whether everything on screen is real pixels; if not, starts loading what is missing. */
    boolean draw(Canvas canvas, RectF area, int centreX, int centreY, int scale, Paint paint) {
        boolean sideways = info.orientation == 6 || info.orientation == 8;
        float halfWidth = (sideways ? area.height() : area.width()) / 2, halfHeight = (sideways ? area.width() : area.height()) / 2;
        int x = centreX / scale, y = centreY / scale; // whole numbers keep pixels sharp
        canvas.save();
        canvas.clipRect(area);
        canvas.translate(Math.round(area.centerX()), Math.round(area.centerY()));
        canvas.rotate(rotation(info.orientation));
        canvas.translate(-x, -y);
        canvas.drawBitmap(preview, null, new RectF(0, 0, width / scale, height / scale), paint);

        long nearest = -1;
        double distance = Double.MAX_VALUE;
        // A RAW's preview is already sharper than a quarter-size view needs.
        if (hasDetail() && (jpg || scale < 4)) {
            int lastColumn = Math.min((width / scale - 1) / TILE, (int) (x + halfWidth) / TILE);
            int lastRow = Math.min((height / scale - 1) / TILE, (int) (y + halfHeight) / TILE);
            for (int row = Math.max(0, (int) (y - halfHeight) / TILE); row <= lastRow; row++) {
                for (int column = Math.max(0, (int) (x - halfWidth) / TILE); column <= lastColumn; column++) {
                    long key = (long) scale << 40 | (long) row << 20 | column;
                    if (tiles.containsKey(key)) {
                        Bitmap tile = tiles.get(key);
                        int left = column * TILE, top = row * TILE;
                        if (tile != null)
                            canvas.drawBitmap(tile, null, new RectF(left, top, left + tile.getWidth(), top + tile.getHeight()), paint);
                        continue;
                    }
                    double away = Math.hypot((column + 0.5) * TILE - x, (row + 0.5) * TILE - y);
                    if (away < distance) {
                        distance = away;
                        nearest = key;
                    }
                }
            }
        }
        canvas.restore();
        if (nearest >= 0 && !busy) load(nearest);
        return nearest < 0;
    }

    static int rotation(int orientation) {
        return orientation == 6 ? 90 : orientation == 8 ? 270 : orientation == 3 ? 180 : 0;
    }

    /** One tile at a time; the redraw afterwards asks for the next, wherever the view is by then. */
    private void load(final long key) {
        busy = true;
        loader.execute(new Runnable() {
            @Override
            public void run() {
                if (closed) return;
                Bitmap tile = null;
                try {
                    tile = decode((int) (key >> 40), (int) (key >> 20 & 0xFFFFF), (int) (key & 0xFFFFF));
                } catch (IOException e) {
                    // the preview stays visible there
                } catch (OutOfMemoryError e) {
                    // likewise
                }
                final Bitmap result = tile;
                handler.post(new Runnable() {
                    @Override
                    public void run() {
                        busy = false;
                        if (closed) return;
                        tiles.put(key, result);
                        redraw.run();
                    }
                });
            }
        });
    }

    private Bitmap decode(int scale, int row, int column) throws IOException {
        int left = column * TILE, top = row * TILE;
        int w = Math.min(TILE, width / scale - left), h = Math.min(TILE, height / scale - top);
        if (jpg) {
            if (decoder == null) decoder = BitmapRegionDecoder.newInstance(file.getPath(), false);
            BitmapFactory.Options options = new BitmapFactory.Options();
            options.inPreferredConfig = Bitmap.Config.ARGB_8888;
            options.inSampleSize = scale;
            return decoder.decodeRegion(new Rect(left * scale, top * scale, (left + w) * scale, (top + h) * scale), options);
        }
        if (raw == null) {
            RawImage image = new RawImage(file, info.raw);
            Bitmap small = Bitmap.createScaledBitmap(preview, 200, 132, true);
            int[] pixels = new int[200 * 132];
            small.getPixels(pixels, 0, 200, 0, 0, 200, 132);
            image.matchColours(pixels);
            raw = image;
        }
        int[] pixels = scale == 1 ? raw.full(left, top, w, h) : raw.half(left, top, w, h);
        return Bitmap.createBitmap(pixels, w, h, Bitmap.Config.ARGB_8888);
    }
}
