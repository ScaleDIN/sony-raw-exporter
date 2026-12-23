package com.rawexporter;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.RectF;
import android.os.Handler;
import android.view.View;

import com.rawexporter.core.Burst;
import com.rawexporter.core.Catalog;
import com.rawexporter.core.PhotoInfo;
import com.rawexporter.core.RawAnalysis;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

/** Browses the card on the camera's screen, as a grid, one photo at a time or magnified, and marks photos to send. */
class PickerView extends View {
    private static final int COLUMNS = 4, ROWS = 3, KEEP = 36;
    /** Values of zoom: photo pixels per screen pixel when magnified. */
    private static final int GRID = -1, FIT = 0;
    /** Values of overlay, for the whole-photo view. */
    private static final int PLAIN = 0, HISTOGRAM = 1, SHARPNESS = 2;
    private static final int PAN_FIRST = 120, PAN_REPEAT = 60;
    private static final int ORANGE = 0xFFE8762D;

    private static class Picture {
        Bitmap bitmap; // null if the file has no usable image
        int orientation = 1;
        // Only for the large picture:
        File file;
        PhotoInfo info;
        boolean jpg;
        int fullWidth, fullHeight;
    }

    /** Checks done so far on one photo. */
    private static class Checks {
        RawAnalysis.Histogram histogram;
        RawAnalysis.Sharpness sharpness;
        boolean histogramDone, sharpnessDone; // also when it failed
    }

    private final Catalog catalog;
    private final Map<String, Long> picked; // path -> size, in picking order
    private final Handler handler = new Handler();
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
    private final ExecutorService thumbLoader = Executors.newSingleThreadExecutor();
    private final ExecutorService largeLoader = Executors.newSingleThreadExecutor();
    private final ExecutorService zoomLoader = Executors.newSingleThreadExecutor();
    private final Runnable redraw = new Runnable() {
        @Override
        public void run() {
            invalidate();
        }
    };
    private final Set<String> loading = new HashSet<String>();
    private final Map<String, Picture> thumbs = new LinkedHashMap<String, Picture>(KEEP, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, Picture> eldest) {
            return size() > KEEP;
        }
    };

    private final ExecutorService checkLoader = Executors.newSingleThreadExecutor();
    private final Map<String, Checks> checks = new LinkedHashMap<String, Checks>(16, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, Checks> eldest) {
            return size() > 12;
        }
    };
    private int overlay = PLAIN;
    private AtomicBoolean checkCancelled = new AtomicBoolean();
    private String checking; // overlay and path being worked on
    private int direction = 1; // the way the user last moved through the photos

    /** Told when photos get picked other than by toggle. */
    Runnable onPicked;

    private List<String> photos; // null while the card is being read; only the burst's while comparing one
    private List<String> allPhotos; // null unless comparing a burst
    private final Map<String, Integer> scores = new HashMap<String, Integer>(); // of the burst, in percent
    private String burstStatus;
    private String progress; // of finding or comparing a burst; null when idle
    private float progressDone; // 0 to 1
    private boolean moved; // since the burst was opened
    private AtomicBoolean burstCancelled = new AtomicBoolean();
    private int current;
    private int zoom = GRID;
    private double centreX = 0.5, centreY = 0.5; // as a fraction of the stored photo; kept between photos
    private boolean aiming; // move to the most interesting spot as soon as the photo is ready
    private Zoomer zoomer;
    private Runnable panning;
    private String note;
    private Picture large;
    private volatile String largePath;
    private volatile int firstShown, lastShown = Integer.MAX_VALUE;

    PickerView(Context context, Catalog catalog, Map<String, Long> picked) {
        super(context);
        this.catalog = catalog;
        this.picked = picked;
        thumbLoader.execute(new Runnable() {
            @Override
            public void run() {
                final List<String> found = PickerView.this.catalog.shots();
                handler.post(new Runnable() {
                    @Override
                    public void run() {
                        photos = found;
                        invalidate();
                    }
                });
            }
        });
    }

    void release() {
        stopPanning();
        cancelCheck();
        burstCancelled.set(true);
        dropLarge();
        thumbLoader.shutdownNow();
        largeLoader.shutdownNow();
        checkLoader.shutdownNow();
        zoomLoader.shutdown(); // lets the open photo be closed
        handler.removeCallbacksAndMessages(null);
    }

    void move(int columns, int rows) {
        if (photos == null || photos.isEmpty()) return;
        int target = current + columns + rows * (zoom != GRID ? 1 : COLUMNS);
        // Down from the second-last row should reach the last photo even if nothing is right below.
        if (rows != 0 && zoom == GRID && (target < 0 || (target >= photos.size() && current / COLUMNS == (photos.size() - 1) / COLUMNS)))
            target = current;
        target = Math.max(0, Math.min(photos.size() - 1, target));
        moved = true;
        if (allPhotos == null) { // it was still looking for one
            burstCancelled.set(true);
            progress = null;
        }
        if (zoomer != null) aiming = false;
        if (target != current) direction = target > current ? 1 : -1;
        current = target;
        if (zoom != GRID) loadLarge();
        invalidate();
    }

    void toggle() {
        if (photos == null || photos.isEmpty()) return;
        String path = photos.get(current);
        if (picked.remove(path) == null) pick(path);
        invalidate();
    }

    private void pick(String path) {
        File file = catalog.resolve(path);
        if (file != null) picked.put(path, file.length());
    }

    boolean isBurst() {
        return allPhotos != null;
    }

    /**
     * Shows only the current photo's burst, compares its frames, sorts the sharpest first and picks that one.
     * If there is no burst, opens the photo if asked to.
     */
    void openBurst(final boolean orPhoto) {
        if (photos == null || photos.isEmpty() || allPhotos != null) return;
        burstCancelled.set(true);
        final AtomicBoolean cancelled = burstCancelled = new AtomicBoolean();
        final List<String> shots = photos;
        final int index = current;
        progress = "Looking for the burst...";
        progressDone = 0;
        invalidate();
        checkLoader.execute(new Runnable() {
            @Override
            public void run() {
                if (cancelled.get()) return;
                final List<Burst.Frame> frames = Burst.find(catalog, shots, index, cancelled);
                final List<String> found = paths(frames);
                handler.post(new Runnable() {
                    @Override
                    public void run() {
                        if (cancelled.get()) return;
                        progress = null;
                        invalidate();
                        if (found.size() > 1) enterBurst(found, shots.get(index));
                        else if (orPhoto && zoom == GRID) open();
                    }
                });
                if (frames.size() < 2) return;
                Burst burst = new Burst(frames);
                for (int i = 0; i < frames.size() && !cancelled.get(); i++) {
                    burst.measure(frames.get(i), cancelled);
                    final int done = i + 1;
                    handler.post(new Runnable() {
                        @Override
                        public void run() {
                            if (cancelled.get()) return;
                            showProgress(done, frames.size());
                            invalidate();
                        }
                    });
                }
                if (cancelled.get()) return;
                final boolean ranked = burst.rank();
                final List<String> sorted = paths(frames);
                final Map<String, Integer> percents = new HashMap<String, Integer>();
                for (Burst.Frame frame : frames) if (frame.percent >= 0) percents.put(frame.path, frame.percent);
                handler.post(new Runnable() {
                    @Override
                    public void run() {
                        if (!cancelled.get()) showRanking(ranked, sorted, percents);
                    }
                });
            }
        });
    }

    private static List<String> paths(List<Burst.Frame> frames) {
        List<String> paths = new ArrayList<String>();
        for (Burst.Frame frame : frames) paths.add(frame.path);
        return paths;
    }

    private void enterBurst(List<String> found, String path) {
        allPhotos = photos;
        scores.clear();
        burstStatus = "Burst";
        showProgress(0, found.size());
        moved = false;
        swapPhotos(found, path);
        setZoom(GRID);
    }

    private void showProgress(int done, int all) {
        progress = "Comparing shots: " + done + " of " + all;
        progressDone = (float) done / all;
    }

    private void showRanking(boolean ranked, List<String> sorted, Map<String, Integer> percents) {
        progress = null;
        if (!ranked) {
            burstStatus = "Too little detail to compare";
            invalidate();
            return;
        }
        burstStatus = "Burst: sharpest first";
        scores.putAll(percents);
        boolean stay = moved || zoom != GRID; // don't take away the photo the user is looking at
        swapPhotos(sorted, stay ? photos.get(current) : sorted.get(0));
        boolean any = false;
        for (String path : sorted) any |= picked.containsKey(path);
        if (!any) {
            pick(sorted.get(0));
            if (onPicked != null) onPicked.run();
        }
        invalidate();
    }

    void leaveBurst() {
        if (allPhotos == null) return;
        burstCancelled.set(true);
        progress = null;
        List<String> all = allPhotos;
        allPhotos = null;
        swapPhotos(all, photos.get(current));
        setZoom(GRID);
    }

    private void swapPhotos(List<String> list, String path) {
        photos = list;
        current = Math.max(0, list.indexOf(path));
        firstShown = current / COLUMNS * COLUMNS;
        lastShown = Integer.MAX_VALUE;
    }

    /** Whether a photo looks like part of a burst, as far as its neighbours have been read. */
    private boolean seemsBurst(int index) {
        Picture own = thumbs.get(photos.get(index));
        if (own == null) return false;
        for (int i = index - 1; i <= index + 1; i += 2) {
            Picture next = i < 0 || i >= photos.size() ? null : thumbs.get(photos.get(i));
            if (next != null && Burst.together(own.info, next.info)) return true;
        }
        return false;
    }

    boolean isMagnified() {
        return zoom > FIT;
    }

    /** Grid, whole photo, then straight to 100%; from 25% or 50%, one step closer. */
    void zoomIn() {
        setZoom(zoom == GRID ? FIT : zoom == FIT ? 1 : Math.max(1, zoom / 2));
    }

    /** 100%, 50%, 25%, whole photo, grid. */
    void zoomOut() {
        if (zoom == GRID) leaveBurst();
        else setZoom(zoom == 1 ? 2 : zoom == 2 ? 4 : zoom == 4 ? FIT : GRID);
    }

    /** Centre button: grid to whole photo, then back and forth between that and 100%. */
    void open() {
        setZoom(zoom == FIT ? 1 : FIT);
    }

    void showGrid() {
        setZoom(GRID);
    }

    /** Plain, histogram, sharpness, then the burst if the photo is part of one. */
    void nextOverlay() {
        if (zoom != FIT) return;
        if (overlay == SHARPNESS) openBurst(false);
        overlay = (overlay + 1) % 3;
        cancelCheck();
        invalidate();
    }

    private void cancelCheck() {
        checkCancelled.set(true);
        checking = null;
    }

    boolean isGrid() {
        return zoom == GRID;
    }

    /** Shown instead of the help line until the next button press; null to clear. */
    void showNote(String note) {
        if (note == null && this.note == null) return;
        this.note = note;
        invalidate();
    }

    private void setZoom(int value) {
        if (photos == null || photos.isEmpty()) return;
        stopPanning();
        if (zoom <= FIT && value > FIT) {
            centreX = centreY = 0.5;
            aiming = true;
        }
        zoom = value;
        if (zoom == GRID) {
            cancelCheck();
            dropLarge();
        } else loadLarge();
        invalidate();
    }

    /** To the camera's focus point; else, with the sharpness view on, the sharpest spot; else the middle. */
    private void aim() {
        aiming = false;
        Checks done = overlay == SHARPNESS ? checks.get(photos.get(current)) : null;
        if (large.info.focus != null) {
            centreX = large.info.focus.x;
            centreY = large.info.focus.y;
        } else if (done != null && done.sharpness != null && done.sharpness.bestX >= 0) {
            centreX = (double) done.sharpness.bestX / zoomer.width;
            centreY = (double) done.sharpness.bestY / zoomer.height;
        }
    }

    /** Moves the magnified view, and keeps moving until stopPanning. */
    void startPanning(final int dx, final int dy) {
        stopPanning();
        pan(dx * PAN_FIRST, dy * PAN_FIRST);
        panning = new Runnable() {
            @Override
            public void run() {
                if (panning != this || !pan(dx * PAN_REPEAT, dy * PAN_REPEAT)) return;
                handler.postDelayed(this, 80);
            }
        };
        handler.postDelayed(panning, 350);
    }

    void stopPanning() {
        if (panning != null) handler.removeCallbacks(panning);
        panning = null;
    }

    /** Distances are in screen pixels. Returns false at the edge. */
    private boolean pan(int dx, int dy) {
        if (zoomer == null || zoom <= FIT) return false;
        // Turn the direction on screen into one on the stored, unrotated photo.
        int turn = large.orientation;
        int x = turn == 6 ? dy : turn == 8 ? -dy : turn == 3 ? -dx : dx;
        int y = turn == 6 ? -dx : turn == 8 ? dx : turn == 3 ? -dy : dy;
        aiming = false;
        double beforeX = centreX, beforeY = centreY;
        centreX += (double) x * zoom / zoomer.width;
        centreY += (double) y * zoom / zoomer.height;
        clampCentre();
        invalidate();
        return centreX != beforeX || centreY != beforeY;
    }

    /** Keeps the view inside the photo. */
    private void clampCentre() {
        boolean sideways = large.orientation == 6 || large.orientation == 8;
        float w = area().width(), h = area().height();
        centreX = clamp(centreX, (sideways ? h : w) / 2 * zoom / zoomer.width);
        centreY = clamp(centreY, (sideways ? w : h) / 2 * zoom / zoomer.height);
    }

    private static double clamp(double value, double margin) {
        return margin >= 0.5 ? 0.5 : Math.max(margin, Math.min(1 - margin, value));
    }

    private RectF area() {
        float unit = getHeight() / 480f; // sizes are for a 640x480 screen
        return new RectF(0, 38 * unit, getWidth(), getHeight() - 34 * unit);
    }

    private void dropLarge() {
        if (zoomer != null) zoomer.close();
        zoomer = null;
        large = null;
        largePath = null;
    }

    @Override
    protected void onDraw(Canvas canvas) {
        int width = getWidth(), height = getHeight();
        float unit = height / 480f;
        canvas.drawColor(Color.BLACK);
        if (photos == null || photos.isEmpty()) {
            text(canvas, photos == null ? "Reading card..." : "No photos on the card", width / 2f, height / 2f, 26 * unit, Color.WHITE, Paint.Align.CENTER);
            return;
        }
        if (zoom == GRID) drawGrid(canvas, area(), unit);
        else drawSingle(canvas, area(), unit);
        if (progress != null) drawProgress(canvas, area(), unit);

        long total = 0;
        for (long size : picked.values()) total += size;
        String summary = picked.isEmpty() ? "Pick photos to send" : picked.size() + " selected, " + (total + 500000) / 1000000 + " MB";
        text(canvas, summary, 10 * unit, 27 * unit, 22 * unit, picked.isEmpty() ? Color.WHITE : ORANGE, Paint.Align.LEFT);
        text(canvas, (current + 1) + "/" + photos.size(), width - 10 * unit, 27 * unit, 22 * unit, Color.WHITE, Paint.Align.RIGHT);
        if (allPhotos != null && zoom == GRID)
            text(canvas, burstStatus, width / 2f + 20 * unit, 27 * unit, 18 * unit, Color.LTGRAY, Paint.Align.CENTER);
        String help = zoom == GRID && allPhotos != null ? "Fn: select    Centre: view    Play: all photos    MENU: send"
            : zoom == GRID && seemsBurst(current) ? "Fn: select    Centre: view    Play: compare burst    MENU: send"
            : zoom == GRID ? "Fn: select    Centre: view    MENU: send    Half-press: exit"
            : zoom == FIT ? "Fn: select    Centre: 100%    Up: checks    Down: grid"
            : "Fn: select    Centre: whole photo    Arrows: move    Wheel: next";
        text(canvas, note != null ? note : help,
            width / 2f, height - 11 * unit, 18 * unit, Color.LTGRAY, Paint.Align.CENTER);
    }

    private void drawGrid(Canvas canvas, RectF area, float unit) {
        int row = current / COLUMNS;
        int firstRow = firstShown / COLUMNS;
        if (row < firstRow) firstRow = row;
        if (row >= firstRow + ROWS) firstRow = row - ROWS + 1;
        firstShown = firstRow * COLUMNS;
        lastShown = Math.min(photos.size(), firstShown + COLUMNS * ROWS) - 1;
        float cellWidth = area.width() / COLUMNS, cellHeight = area.height() / ROWS, gap = 5 * unit;
        for (int i = firstShown; i <= lastShown; i++) {
            float left = area.left + i % COLUMNS * cellWidth, top = area.top + (i / COLUMNS - firstRow) * cellHeight;
            RectF cell = new RectF(left + gap, top + gap, left + cellWidth - gap, top + cellHeight - gap);
            String path = photos.get(i);
            fill(canvas, cell, 0xFF222222);
            Picture picture = thumbs.get(path);
            if (picture == null) loadThumb(i, path);
            else draw(canvas, picture, new RectF(cell.left, cell.top, cell.right, cell.bottom - 20 * unit));
            text(canvas, path.substring(path.indexOf('/') + 1), cell.centerX(), cell.bottom - 5 * unit, 15 * unit, Color.WHITE, Paint.Align.CENTER);
            if (picked.containsKey(path)) tick(canvas, cell.right - 28 * unit, cell.top + 4 * unit, 24 * unit);
            if (allPhotos != null) drawScore(canvas, path, "", cell.left + 4 * unit, cell.top + 4 * unit, 52 * unit, unit);
            else if (seemsBurst(i)) badge(canvas, "burst", cell.left + 4 * unit, cell.top + 4 * unit, 46 * unit, unit, Color.WHITE);
            if (i == current) outline(canvas, cell, Color.WHITE, 4 * unit);
        }
    }

    private void drawSingle(Canvas canvas, RectF area, float unit) {
        String path = photos.get(current);
        // The thumbnail fills in until the larger image is ready.
        Picture picture = large != null ? large : thumbs.get(path);
        String name = path.substring(path.indexOf('/') + 1);
        if (zoom > FIT && zoomer != null) {
            if (aiming) aim();
            clampCentre();
            boolean complete = zoomer.draw(canvas, area, (int) (centreX * zoomer.width), (int) (centreY * zoomer.height), zoom, paint);
            drawMap(canvas, area, unit);
            name += "  " + 100 / zoom + "%" + (!zoomer.hasDetail() ? " (preview only)" : complete ? "" : " ...");
        } else if (picture != null) {
            draw(canvas, picture, area);
            if (overlay != PLAIN && large != null && large.bitmap != null) {
                String status = drawOverlay(canvas, path, area, unit);
                drawFocus(canvas, area, unit);
                if (status != null) {
                    fill(canvas, new RectF(area.centerX() - 165 * unit, area.bottom - 34 * unit, area.centerX() + 165 * unit, area.bottom - 6 * unit), 0xB0000000);
                    text(canvas, status, area.centerX(), area.bottom - 14 * unit, 19 * unit, Color.WHITE, Paint.Align.CENTER);
                }
            } else if (large != null && large.bitmap != null) drawFocus(canvas, area, unit);
        }
        text(canvas, name, area.centerX(), area.top - 11 * unit, 18 * unit, Color.LTGRAY, Paint.Align.CENTER);
        if (allPhotos != null) drawScore(canvas, path, "Sharpness ", area.left + 10 * unit, area.top + 10 * unit, 140 * unit, unit);
        if (picked.containsKey(path)) tick(canvas, area.right - 58 * unit, area.top + 10 * unit, 48 * unit);
    }

    /** How sharp a frame is compared to the burst's best. */
    private void drawScore(Canvas canvas, String path, String label, float x, float y, float width, float unit) {
        Integer score = scores.get(path);
        if (score != null) badge(canvas, label + score + "%", x, y, width, unit, score == 100 ? ORANGE : Color.WHITE);
    }

    private void drawProgress(Canvas canvas, RectF area, float unit) {
        float left = area.centerX() - 150 * unit, right = area.centerX() + 150 * unit;
        float top = area.centerY() - 34 * unit, bottom = area.centerY() + 34 * unit;
        fill(canvas, new RectF(left, top, right, bottom), 0xE0000000);
        outline(canvas, new RectF(left, top, right, bottom), Color.WHITE, unit);
        text(canvas, progress, area.centerX(), top + 28 * unit, 20 * unit, Color.WHITE, Paint.Align.CENTER);
        left += 16 * unit;
        right -= 16 * unit;
        fill(canvas, new RectF(left, bottom - 24 * unit, right, bottom - 14 * unit), 0xFF444444);
        fill(canvas, new RectF(left, bottom - 24 * unit, left + (right - left) * progressDone, bottom - 14 * unit), ORANGE);
    }

    private void badge(Canvas canvas, String text, float x, float y, float width, float unit, int color) {
        fill(canvas, new RectF(x, y, x + width, y + 21 * unit), 0xB0000000);
        text(canvas, text, x + width / 2, y + 16 * unit, 16 * unit, color, Paint.Align.CENTER);
    }

    /** Returns a message to show, or null. */
    private String drawOverlay(Canvas canvas, String path, RectF area, float unit) {
        Checks done = checks.get(path);
        if (done == null) checks.put(path, done = new Checks());
        boolean raw = large.info.raw != null;
        if (overlay == HISTOGRAM) {
            if (!done.histogramDone) {
                check(path, large);
                return "Reading histogram...";
            }
            checkAhead();
            if (done.histogram == null) return "Histogram not available";
            drawHistogram(canvas, done.histogram, raw, area, unit);
            return null;
        }
        if (!raw) return "Sharpness needs a RAW file";
        if (!done.sharpnessDone) {
            check(path, large);
            return "Checking sharpness...";
        }
        checkAhead();
        if (done.sharpness == null) return "Sharpness not available";
        drawSharpness(canvas, done.sharpness, area, unit);
        PhotoInfo.Focus focus = large.info.focus;
        if (focus != null) {
            boolean sharp = done.sharpness.sharpNear(focus.x * large.fullWidth, focus.y * large.fullHeight, large.fullWidth / 36);
            return sharp ? "Sharp at the focus point" : "No sharp detail at the focus point";
        }
        if (done.sharpness.bestX < 0) return "Nothing clearly sharp found";
        return large.info.manualFocus ? "Manual focus" : "Focus point not recorded";
    }

    /** Green corners, like the camera's own focus frame. */
    private void drawFocus(Canvas canvas, RectF area, float unit) {
        PhotoInfo.Focus focus = large.info.focus;
        if (focus == null) return;
        boolean sideways = large.orientation == 6 || large.orientation == 8;
        float w = large.fullWidth, h = large.fullHeight;
        float scale = Math.min(area.width() / (sideways ? h : w), area.height() / (sideways ? w : h));
        canvas.save();
        canvas.translate(area.centerX(), area.centerY());
        canvas.rotate(Zoomer.rotation(large.orientation));
        float x = (float) (focus.x - 0.5) * w * scale, y = (float) (focus.y - 0.5) * h * scale;
        float half = 24 * unit, arm = 13 * unit;
        paint.setColor(0xFF30F060);
        paint.setStrokeWidth(3 * unit);
        for (int sx = -1; sx <= 1; sx += 2) {
            for (int sy = -1; sy <= 1; sy += 2) {
                float cx = x + sx * half, cy = y + sy * half;
                canvas.drawLine(cx, cy, cx - sx * arm, cy, paint);
                canvas.drawLine(cx, cy, cx, cy - sy * arm, paint);
            }
        }
        canvas.restore();
    }

    /** Starts the current check for a photo unless it is done or running. The picture is only needed for a JPG. */
    private void check(final String path, final Picture picture) {
        final int wanted = overlay;
        String task = wanted + path;
        if (task.equals(checking) || isChecked(path, wanted)) return;
        cancelCheck();
        checking = task;
        final AtomicBoolean cancelled = checkCancelled = new AtomicBoolean();
        checkLoader.execute(new Runnable() {
            @Override
            public void run() {
                if (cancelled.get()) return;
                RawAnalysis.Histogram histogram = null;
                RawAnalysis.Sharpness sharpness = null;
                try {
                    File file = catalog.resolve(path);
                    PhotoInfo.Raw raw = file == null ? null : PhotoInfo.read(file).raw;
                    if (raw != null && wanted == SHARPNESS) sharpness = RawAnalysis.sharpness(file, raw, cancelled);
                    else if (raw != null) histogram = RawAnalysis.histogram(file, raw);
                    else if (picture != null && wanted == HISTOGRAM) histogram = histogram(picture.bitmap);
                } catch (IOException e) {
                    // shown as no result
                } catch (OutOfMemoryError e) {
                    // likewise
                }
                final RawAnalysis.Histogram foundHistogram = histogram;
                final RawAnalysis.Sharpness foundSharpness = sharpness;
                handler.post(new Runnable() {
                    @Override
                    public void run() {
                        if (cancelled.get()) return;
                        checking = null;
                        Checks done = checks.get(path);
                        if (done == null) checks.put(path, done = new Checks());
                        if (wanted == SHARPNESS) {
                            done.sharpness = foundSharpness;
                            done.sharpnessDone = true;
                        } else {
                            done.histogram = foundHistogram;
                            done.histogramDone = true;
                        }
                        invalidate();
                    }
                });
            }
        });
    }

    private boolean isChecked(String path, int wanted) {
        Checks done = checks.get(path);
        return done != null && (wanted == SHARPNESS ? done.sharpnessDone : done.histogramDone);
    }

    /** Once the photo on screen is done, checks the one the user is likely to look at next. */
    private void checkAhead() {
        int next = current + direction;
        if (checking == null && next >= 0 && next < photos.size() && isRaw(photos.get(next))) check(photos.get(next), null);
    }

    private static boolean isRaw(String path) {
        return path.toUpperCase(java.util.Locale.US).endsWith(".ARW");
    }

    /** From the picture as shown, for photos without readable sensor data. */
    private static RawAnalysis.Histogram histogram(Bitmap bitmap) {
        RawAnalysis.Histogram result = new RawAnalysis.Histogram();
        int width = bitmap.getWidth(), total = 0;
        int[] line = new int[width];
        for (int y = 0; y < bitmap.getHeight(); y += 4) {
            bitmap.getPixels(line, 0, width, 0, y, width, 1);
            for (int pixel : line)
                for (int channel = 0; channel < 3; channel++) result.counts[channel][pixel >> 16 - 8 * channel & 0xFF]++;
            total += width;
        }
        for (int channel = 0; channel < 3; channel++)
            result.clipped[channel] = 100f * (result.counts[channel][254] + result.counts[channel][255]) / total;
        return result;
    }

    private void drawHistogram(Canvas canvas, RawAnalysis.Histogram histogram, boolean raw, RectF area, float unit) {
        int[] colours = {0xFFFF5050, 0xFF50E050, 0xFF6090FF};
        float left = area.left + 10 * unit, bottom = area.bottom - 34 * unit, width = 256 * unit, height = 110 * unit;
        fill(canvas, new RectF(left, bottom - height - 6 * unit, left + width, area.bottom - 6 * unit), 0xB0000000);
        float highest = 1;
        for (int[] counts : histogram.counts)
            for (int i = 2; i < 254; i += 2) highest = Math.max(highest, counts[i] + counts[i + 1]);
        for (int channel = 0; channel < 3; channel++) {
            paint.setColor(colours[channel]);
            paint.setStrokeWidth(1.5f * unit);
            float before = 0;
            for (int i = 0; i < 256; i += 2) {
                float now = Math.min(1, (histogram.counts[channel][i] + histogram.counts[channel][i + 1]) / highest) * height;
                if (i > 0) canvas.drawLine(left + (i - 2) * unit, bottom - before, left + i * unit, bottom - now, paint);
                before = now;
            }
            String percent = String.format(java.util.Locale.US, histogram.clipped[channel] < 1 ? "%.2f%%" : "%.1f%%", histogram.clipped[channel]);
            text(canvas, percent, left + (120 + channel * 54) * unit, area.bottom - 13 * unit, 16 * unit, colours[channel], Paint.Align.CENTER);
        }
        text(canvas, (raw ? "RAW" : "JPG") + " clip", left + 6 * unit, area.bottom - 13 * unit, 16 * unit, Color.WHITE, Paint.Align.LEFT);
    }

    /** Dims the photo and marks sharp cells in orange, with a frame around the sharpest spot. */
    private void drawSharpness(Canvas canvas, RawAnalysis.Sharpness sharpness, RectF area, float unit) {
        boolean sideways = large.orientation == 6 || large.orientation == 8;
        float w = large.fullWidth, h = large.fullHeight;
        float scale = Math.min(area.width() / (sideways ? h : w), area.height() / (sideways ? w : h));
        canvas.save();
        canvas.translate(area.centerX(), area.centerY());
        canvas.rotate(Zoomer.rotation(large.orientation));
        canvas.translate(-w * scale / 2, -h * scale / 2);
        fill(canvas, new RectF(0, 0, w * scale, h * scale), 0x90000000);
        float size = sharpness.cell * scale;
        for (int i = 0; i < sharpness.values.length; i++) {
            float value = sharpness.values[i];
            if (value <= 0) continue;
            float x = i % sharpness.columns * size, y = i / sharpness.columns * size;
            fill(canvas, new RectF(x, y, x + size, y + size), (int) (70 + 185 * value) << 24 | ORANGE & 0xFFFFFF);
        }
        if (sharpness.bestX >= 0) {
            float x = sharpness.bestX * scale, y = sharpness.bestY * scale, half = 18 * unit;
            outline(canvas, new RectF(x - half, y - half, x + half, y + half), Color.WHITE, 2 * unit);
        }
        canvas.restore();
    }

    /** Small outline of the photo showing which part is on screen. */
    private void drawMap(Canvas canvas, RectF area, float unit) {
        boolean sideways = large.orientation == 6 || large.orientation == 8;
        float w = 90 * unit, h = w * zoomer.height / zoomer.width;
        float right = area.right - 10 * unit, bottom = area.bottom - 10 * unit;
        canvas.save();
        canvas.translate(right - (sideways ? h : w) / 2, bottom - (sideways ? w : h) / 2);
        canvas.rotate(Zoomer.rotation(large.orientation));
        fill(canvas, new RectF(-w / 2, -h / 2, w / 2, h / 2), 0x80000000);
        outline(canvas, new RectF(-w / 2, -h / 2, w / 2, h / 2), Color.WHITE, unit);
        float x = (float) (centreX - 0.5) * w, y = (float) (centreY - 0.5) * h, shrink = w * zoom / zoomer.width / 2;
        float halfW = Math.min(w / 2, (sideways ? area.height() : area.width()) * shrink);
        float halfH = Math.min(h / 2, (sideways ? area.width() : area.height()) * shrink);
        outline(canvas, new RectF(x - halfW, y - halfH, x + halfW, y + halfH), ORANGE, 2 * unit);
        canvas.restore();
    }

    private void draw(Canvas canvas, Picture picture, RectF area) {
        if (picture.bitmap == null) return;
        boolean sideways = picture.orientation == 6 || picture.orientation == 8;
        float w = picture.bitmap.getWidth(), h = picture.bitmap.getHeight();
        float scale = Math.min(area.width() / (sideways ? h : w), area.height() / (sideways ? w : h));
        canvas.save();
        canvas.translate(area.centerX(), area.centerY());
        canvas.rotate(Zoomer.rotation(picture.orientation));
        canvas.drawBitmap(picture.bitmap, null, new RectF(-w * scale / 2, -h * scale / 2, w * scale / 2, h * scale / 2), paint);
        canvas.restore();
    }

    private void text(Canvas canvas, String text, float x, float y, float size, int color, Paint.Align align) {
        paint.setStyle(Paint.Style.FILL);
        paint.setColor(color);
        paint.setTextSize(size);
        paint.setTextAlign(align);
        canvas.drawText(text, x, y, paint);
    }

    private void fill(Canvas canvas, RectF area, int color) {
        paint.setStyle(Paint.Style.FILL);
        paint.setColor(color);
        canvas.drawRect(area, paint);
    }

    private void outline(Canvas canvas, RectF area, int color, float thickness) {
        paint.setStyle(Paint.Style.STROKE);
        paint.setStrokeWidth(thickness);
        paint.setColor(color);
        canvas.drawRect(area, paint);
    }

    private void tick(Canvas canvas, float x, float y, float size) {
        fill(canvas, new RectF(x, y, x + size, y + size), ORANGE);
        paint.setColor(Color.BLACK);
        paint.setStrokeWidth(size / 7);
        canvas.drawLine(x + size * 0.2f, y + size * 0.5f, x + size * 0.43f, y + size * 0.75f, paint);
        canvas.drawLine(x + size * 0.4f, y + size * 0.75f, x + size * 0.8f, y + size * 0.25f, paint);
    }

    private void loadThumb(final int index, final String path) {
        if (!loading.add(path)) return;
        thumbLoader.execute(new Runnable() {
            @Override
            public void run() {
                // Skip photos that were scrolled past while waiting.
                boolean shown = index >= firstShown && index <= lastShown;
                final Picture picture = shown ? read(path, false) : null;
                handler.post(new Runnable() {
                    @Override
                    public void run() {
                        loading.remove(path);
                        if (picture != null) thumbs.put(path, picture);
                        invalidate();
                    }
                });
            }
        });
    }

    private void loadLarge() {
        final String path = photos.get(current);
        if (path.equals(largePath)) return;
        dropLarge();
        largePath = path;
        // Don't wait for the picture; and keep a check that was already started ahead for this photo.
        if (!(overlay + path).equals(checking)) cancelCheck();
        if (overlay != PLAIN && isRaw(path)) check(path, null);
        largeLoader.execute(new Runnable() {
            @Override
            public void run() {
                if (!path.equals(largePath)) return;
                final Picture picture = read(path, true);
                handler.post(new Runnable() {
                    @Override
                    public void run() {
                        if (!path.equals(largePath)) return;
                        large = picture;
                        if (picture.bitmap != null)
                            zoomer = new Zoomer(picture.file, picture.info, picture.bitmap, picture.jpg,
                                picture.fullWidth, picture.fullHeight, zoomLoader, handler, redraw);
                        invalidate();
                    }
                });
            }
        });
    }

    private Picture read(String path, boolean big) {
        Picture picture = new Picture();
        try {
            File file = catalog.resolve(path);
            if (file == null) return picture;
            PhotoInfo info = PhotoInfo.read(file);
            picture.orientation = info.orientation;
            picture.file = file;
            picture.info = info;
            picture.jpg = path.toUpperCase(java.util.Locale.US).endsWith(".JPG");
            BitmapFactory.Options options = new BitmapFactory.Options();
            options.inPreferredConfig = Bitmap.Config.ARGB_8888;
            if (big && picture.jpg) {
                options.inJustDecodeBounds = true;
                BitmapFactory.decodeFile(file.getPath(), options);
                options.inJustDecodeBounds = false;
                picture.fullWidth = options.outWidth;
                picture.fullHeight = options.outHeight;
                options.inSampleSize = sample(options.outWidth);
                picture.bitmap = BitmapFactory.decodeFile(file.getPath(), options);
            } else {
                PhotoInfo.Jpeg jpeg = big ? info.preview : info.thumbnail;
                if (jpeg == null) return picture;
                // Full size, not reduced to the screen: the magnified view uses it too.
                byte[] data = jpeg.read(file);
                picture.bitmap = BitmapFactory.decodeByteArray(data, 0, data.length, options);
                if (picture.bitmap == null) return picture;
                picture.fullWidth = info.raw != null ? info.raw.width : picture.bitmap.getWidth();
                picture.fullHeight = info.raw != null ? info.raw.height : picture.bitmap.getHeight();
            }
        } catch (IOException e) {
            // shown as an empty cell with its name
        } catch (OutOfMemoryError e) {
            // likewise
        }
        return picture;
    }

    /** Largest power of two that keeps the image at least as wide as the screen. */
    private static int sample(int width) {
        int sample = 1;
        while (width / (sample * 2) >= 640) sample *= 2;
        return sample;
    }
}
