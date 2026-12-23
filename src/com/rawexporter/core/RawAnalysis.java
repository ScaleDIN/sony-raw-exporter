package com.rawexporter.core;

import java.io.File;
import java.io.IOException;
import java.util.Arrays;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/** Exposure and focus checks on a RAW's sensor data. Both sample the picture, so they stay quick. */
public class RawAnalysis {
    /** Close enough for comparing sharpness, which was tuned with it; the histogram uses the photo's own black. */
    private static final int BLACK = 512, CLIPPED = 16200, WHITE = 16383;
    static final int BINS = 29; // half stops of brightness

    /** How many pixels have each brightness (256 steps, gamma-corrected), for red, green and blue. */
    public static class Histogram {
        public final int[][] counts = new int[3][256];
        /** Percentage of each colour's pixels at the sensor's limit, where detail can't be recovered. */
        public final float[] clipped = new float[3];
    }

    /** How sharp each square cell of the picture is, from 0 (blurred or featureless) to 1. */
    public static class Sharpness {
        public int cell, columns, rows;
        public float[] values;
        /** Middle of the sharpest part, in sensor pixels; -1 if nothing is clearly sharp. */
        public int bestX = -1, bestY = -1;

        /** Whether there is sharp detail within a given distance, in sensor pixels, of a point. */
        public boolean sharpNear(double x, double y, int distance) {
            for (int i = 0; i < values.length; i++) {
                if (values[i] > 0.3f && Math.abs((i % columns + 0.5) * cell - x) <= distance
                    && Math.abs((i / columns + 0.5) * cell - y) <= distance) return true;
            }
            return false;
        }
    }

    /** What Burst needs to compare a shot with others. */
    static class Detail {
        /** Total variance over small steps, and brightness, of each cell. */
        float[] change, level;
        /** Variance that noise alone gives at each brightness (see bin); 0 where unknown. */
        float[] noise;
    }

    /** Raw measurements of each cell; see measure. */
    private static class Cells {
        int cell, columns, rows;
        float[] fine, small, large, level;
    }

    public static Histogram histogram(File file, PhotoInfo.Raw raw) throws IOException {
        Histogram result = new Histogram();
        int[] scale = new int[WHITE + 1];
        int black = BlackLevel.read(file, raw.privateData);
        for (int i = 0; i <= WHITE; i++)
            scale[i] = (int) (255 * Math.pow(Math.max(0, i - black) / (double) (WHITE - black), 1 / 2.2));
        int samples = 48, width = raw.width & ~1, total = 0;
        int[] over = new int[3];
        int[] v = new int[2 * width];
        RawImage image = new RawImage(file, raw);
        try {
            for (int i = 0; i < samples; i++) {
                image.readArea(0, (int) ((i + 0.5) * raw.height / samples) & ~1, width, 2, v);
                for (int x = 0; x < width; x += 2) {
                    for (int channel = 0; channel < 3; channel++) {
                        int value = v[channel == 0 ? x : channel == 1 ? x + 1 : width + x + 1];
                        result.counts[channel][scale[Math.min(WHITE, value)]]++;
                        if (value >= CLIPPED) over[channel]++;
                    }
                    total++;
                }
            }
        } finally {
            image.close();
        }
        for (int channel = 0; channel < 3; channel++) result.clipped[channel] = 100f * over[channel] / total;
        return result;
    }

    /**
     * Compares how much green brightness changes in one step of 6 pixels with three steps of 2 across
     * the same pixels. At a sharp edge one small step makes the whole change, so the squares add up to
     * the same; across a blurred edge the steps share it, giving a third. Noise adds a known amount to
     * each, so it can be taken off. Reads 8 rows per row of cells. Returns null if cancelled.
     */
    public static Sharpness sharpness(File file, PhotoInfo.Raw raw, AtomicBoolean cancelled) throws IOException {
        Cells measured = scan(file, raw, false, cancelled);
        if (measured == null) return null;
        Sharpness result = new Sharpness();
        int cell = result.cell = measured.cell, columns = result.columns = measured.columns, rows = result.rows = measured.rows;
        int cells = columns * rows;
        float[] fine = measured.fine, small = measured.small, large = measured.large;

        float[] noise = noise(fine, measured.level);
        float[] score = new float[cells];
        for (int i = 0; i < cells; i++) {
            float n = Math.min(fine[i], 1.5f * noise[i]);
            float whole = large[i] - 2 * n, steps = small[i] - 6 * n;
            if (whole > 6 * n && whole > 0) score[i] = Math.max(0, Math.min(1, (steps / whole - 0.42f) / 0.4f));
        }
        // A lone cell is more likely chance than focus.
        float[] kept = result.values = new float[cells];
        for (int i = 0; i < cells; i++)
            if (score[i] > 0 && around(score, columns, rows, i, 1, true) >= 2) kept[i] = score[i];
        float most = 2; // less than this in 5x5 cells isn't worth pointing out
        for (int i = 0; i < cells; i++) {
            if (kept[i] == 0) continue;
            float sum = around(kept, columns, rows, i, 2, false) + 2 * kept[i]; // prefer a cell that is sharp itself
            if (sum <= most) continue;
            most = sum;
            result.bestX = i % columns * cell + cell / 2;
            result.bestY = i / columns * cell + cell / 2;
        }
        return result;
    }

    /** Returns null if cancelled. */
    static Detail detail(File file, PhotoInfo.Raw raw, AtomicBoolean cancelled) throws IOException {
        Cells cells = scan(file, raw, true, cancelled);
        if (cells == null) return null;
        Detail result = new Detail();
        result.change = cells.small;
        result.level = cells.level;
        result.noise = noiseCurve(cells.fine, cells.level);
        for (int b = 0; b < BINS; b++) result.noise[b] *= 6; // as change adds up three steps of two pixels each
        return result;
    }

    /** Measures every cell, either fully or in half the time without large. Returns null if cancelled. */
    private static Cells scan(final File file, final PhotoInfo.Raw raw, final boolean quick, final AtomicBoolean cancelled) throws IOException {
        Cells result = new Cells();
        final int cell = result.cell = raw.height > 4500 ? 64 : 48;
        final int columns = result.columns = raw.width / cell, rows = result.rows = raw.height / cell;
        int cells = columns * rows;
        final float[] fine = result.fine = new float[cells], small = result.small = new float[cells];
        final float[] large = result.large = new float[cells], level = result.level = new float[cells];
        final AtomicInteger nextRow = new AtomicInteger();
        final AtomicReference<IOException> failure = new AtomicReference<IOException>();
        Runnable work = new Runnable() {
            @Override
            public void run() {
                int groups = (columns * cell + 31) / 32, stride = groups * 16;
                int[] v = new int[8 * stride];
                try {
                    RawImage image = new RawImage(file, raw);
                    try {
                        int row;
                        while (!cancelled.get() && (row = nextRow.getAndIncrement()) < rows) {
                            int top = row * cell + (cell / 2 - 4 & ~1);
                            image.readGreen(top, quick ? 2 : 1, groups, quick ? 4 : 8, v);
                            for (int column = 0; column < columns; column++) {
                                int left = column * cell / 2, i = row * columns + column;
                                if (quick) measureQuick(v, stride, left, cell / 2, i, fine, small, level);
                                else measure(v, stride, left, cell / 2, i, fine, small, large, level);
                            }
                        }
                    } finally {
                        image.close();
                    }
                } catch (IOException e) {
                    failure.set(e);
                }
            }
        };
        // The calling thread does its share too.
        Thread[] helpers = new Thread[Math.min(4, Runtime.getRuntime().availableProcessors()) - 1];
        for (int i = 0; i < helpers.length; i++) {
            helpers[i] = new Thread(work, "sharpness");
            helpers[i].start();
        }
        work.run();
        for (Thread helper : helpers) {
            try {
                helper.join();
            } catch (InterruptedException e) {
                cancelled.set(true); // the app is closing
            }
        }
        if (failure.get() != null) throw failure.get();
        return cancelled.get() ? null : result;
    }

    /** Adds up the cells within a distance of cell i, without i itself; or counts those above 0.25. */
    private static float around(float[] values, int columns, int rows, int i, int distance, boolean count) {
        float sum = 0;
        int row = i / columns, column = i % columns;
        for (int y = Math.max(0, row - distance); y <= Math.min(rows - 1, row + distance); y++) {
            for (int x = Math.max(0, column - distance); x <= Math.min(columns - 1, column + distance); x++) {
                float value = values[y * columns + x];
                if (y * columns + x != i) sum += !count ? value : value > 0.25f ? 1 : 0;
            }
        }
        return sum;
    }

    /**
     * Variances for one cell; every one of them is the noise variance times 1, 6, 2 on a flat area.
     * Works on green values as laid out by readGreen: two sensor pixels are one step along a row.
     */
    private static void measure(int[] v, int stride, int left, int width, int i,
                                float[] fine, float[] small, float[] large, float[] level) {
        float fineSum = 0, smallH = 0, largeH = 0, smallV = 0, largeV = 0;
        int levelSum = 0;
        for (int y = 1; y < 7; y++) {
            int at = y * stride + left + 1, end = at + width - 2, shift = y & 1; // diagonal neighbours: i - shift, + 1
            for (; at < end; at++) {
                int own = v[at], up = at - stride - shift, down = at + stride - shift;
                float d = 4 * own - v[up] - v[up + 1] - v[down] - v[down + 1];
                fineSum += d * d;
                levelSum += own;
            }
        }
        for (int y = 0; y < 8; y++) {
            int at = y * stride + left, end = at + width - 3;
            int p = v[at], q = v[at + 1], r = v[at + 2];
            float pq = square(q - p), qr = square(r - q);
            for (; at < end; at++) {
                int s = v[at + 3];
                float rs = square(s - r), whole = s - p;
                smallH += pq + qr + rs;
                largeH += whole * whole;
                p = q;
                q = r;
                r = s;
                pq = qr;
                qr = rs;
            }
        }
        for (int at = left; at < left + width; at++) {
            for (int base = at; base <= at + stride; base += stride) {
                int own = v[base], a = v[base + 2 * stride], b = v[base + 4 * stride], c = v[base + 6 * stride];
                smallV += square(a - own) + square(b - a) + square(c - b);
                largeV += square(c - own);
            }
        }
        int fineCount = 6 * (width - 2), countH = 8 * (width - 3), countV = 2 * width;
        fine[i] = fineSum / fineCount / 20;
        level[i] = (float) levelSum / fineCount - BLACK;
        small[i] = smallH / countH / 2 + smallV / countV / 2;
        large[i] = largeH / countH / 2 + largeV / countV / 2;
    }

    /** Like measure, from every other row: 4 in all, where green pixels are right below each other. */
    private static void measureQuick(int[] v, int stride, int left, int width, int i, float[] fine, float[] small, float[] level) {
        float fineSum = 0, smallH = 0, smallV = 0;
        int levelSum = 0;
        for (int y = 1; y < 3; y++) {
            for (int at = y * stride + left + 1, end = at + width - 2; at < end; at++) {
                int own = v[at];
                fineSum += square(4 * own - v[at - 1] - v[at + 1] - v[at - stride] - v[at + stride]);
                levelSum += own;
            }
        }
        for (int y = 0; y < 4; y++) {
            int at = y * stride + left, end = at + width;
            int before = v[at];
            while (++at < end) {
                int own = v[at];
                smallH += square(own - before);
                before = own;
            }
        }
        for (int at = left, end = left + width; at < end; at++) {
            int a = v[at + stride], b = v[at + 2 * stride];
            smallV += square(a - v[at]) + square(b - a) + square(v[at + 3 * stride] - b);
        }
        int count = 2 * (width - 2);
        fine[i] = fineSum / count / 20;
        level[i] = (float) levelSum / count - BLACK;
        small[i] = 3 * smallH / (4 * (width - 1)) / 2 + smallV / width / 2; // three steps, as in measure
    }

    private static float square(float value) {
        return value * value;
    }

    static int bin(float level) {
        return Math.max(0, Math.min(BINS - 1, (int) (2 * Math.log(Math.max(1, level)) / Math.log(2))));
    }

    /** Typical noise for each brightness: the lower quartile among its cells, or 0 if it has too few. */
    private static float[] noiseCurve(float[] fine, float[] level) {
        int[] bin = new int[fine.length], size = new int[BINS];
        for (int i = 0; i < fine.length; i++) size[bin[i] = bin(level[i])]++;
        float[] typical = new float[BINS];
        for (int b = 0; b < BINS; b++) {
            if (size[b] < 20) continue;
            float[] values = new float[size[b]];
            for (int i = 0, n = 0; i < fine.length; i++) if (bin[i] == b) values[n++] = fine[i];
            Arrays.sort(values);
            typical[b] = values[values.length / 4];
        }
        return typical;
    }

    /** Gives brightnesses without a value that of the nearest one that has some. */
    static float[] fillGaps(float[] curve) {
        float[] result = curve.clone();
        for (int b = 0; b < BINS; b++) {
            for (int away = 1; result[b] == 0 && away < BINS; away++) {
                if (b + away < BINS) result[b] = curve[b + away];
                if (result[b] == 0 && b - away >= 0) result[b] = curve[b - away];
            }
        }
        return result;
    }

    /** Typical noise at each cell's brightness. */
    private static float[] noise(float[] fine, float[] level) {
        float[] typical = fillGaps(noiseCurve(fine, level)), result = new float[fine.length];
        for (int i = 0; i < fine.length; i++) result[i] = typical[bin(level[i])];
        return result;
    }
}
