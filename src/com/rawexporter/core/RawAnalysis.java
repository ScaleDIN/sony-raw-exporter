package com.rawexporter.core;

import java.io.File;
import java.io.IOException;
import java.util.Arrays;
import java.util.concurrent.atomic.AtomicBoolean;

/** Exposure and focus checks on a RAW's sensor data. Both sample the picture, so they stay quick. */
public class RawAnalysis {
    private static final int BLACK = 512, CLIPPED = 16200, WHITE = 16383;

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
    }

    public static Histogram histogram(File file, PhotoInfo.Raw raw) throws IOException {
        Histogram result = new Histogram();
        int[] scale = new int[WHITE + 1];
        for (int i = 0; i <= WHITE; i++)
            scale[i] = (int) (255 * Math.pow(Math.max(0, i - BLACK) / (double) (WHITE - BLACK), 1 / 2.2));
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
        Sharpness result = new Sharpness();
        int cell = result.cell = raw.height > 4500 ? 64 : 48;
        int columns = result.columns = raw.width / cell, rows = result.rows = raw.height / cell;
        int cells = columns * rows, width = columns * cell;
        float[] fine = new float[cells], small = new float[cells], large = new float[cells], level = new float[cells];
        int[] v = new int[8 * width];
        RawImage image = new RawImage(file, raw);
        try {
            for (int row = 0; row < rows; row++) {
                if (cancelled.get()) return null;
                image.readArea(0, row * cell + (cell / 2 - 4 & ~1), width, 8, v);
                for (int column = 0; column < columns; column++)
                    measure(v, width, column * cell, cell, row * columns + column, fine, small, large, level);
            }
        } finally {
            image.close();
        }

        float[] noise = noise(fine, level);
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

    /** Variances for one cell; every one of them is the noise variance times 1, 6, 2 on a flat area. */
    private static void measure(int[] v, int width, int left, int cell, int i,
                                float[] fine, float[] small, float[] large, float[] level) {
        float fineSum = 0, smallH = 0, largeH = 0, smallV = 0, largeV = 0, levelSum = 0;
        int fineCount = 0, countH = 0, countV = 0;
        for (int y = 0; y < 8; y++) {
            int start = y * width + left;
            for (int x = y & 1 ^ 1; x < cell; x += 2) { // green pixels
                int at = start + x, own = v[at];
                if (y > 0 && y < 7 && x > 0 && x < cell - 1) {
                    float d = 4 * own - v[at - width - 1] - v[at - width + 1] - v[at + width - 1] - v[at + width + 1];
                    fineSum += d * d;
                    levelSum += own;
                    fineCount++;
                }
                if (x < cell - 6) {
                    int a = v[at + 2], b = v[at + 4], c = v[at + 6];
                    smallH += square(a - own) + square(b - a) + square(c - b);
                    largeH += square(c - own);
                    countH++;
                }
                if (y < 2) {
                    int a = v[at + 2 * width], b = v[at + 4 * width], c = v[at + 6 * width];
                    smallV += square(a - own) + square(b - a) + square(c - b);
                    largeV += square(c - own);
                    countV++;
                }
            }
        }
        fine[i] = fineSum / fineCount / 20;
        level[i] = levelSum / fineCount - BLACK;
        small[i] = smallH / countH / 2 + smallV / countV / 2;
        large[i] = largeH / countH / 2 + largeV / countV / 2;
    }

    private static float square(float value) {
        return value * value;
    }

    /** Typical noise at each cell's brightness: the lower quartile among cells within half a stop. */
    private static float[] noise(float[] fine, float[] level) {
        int bins = 29;
        int[] bin = new int[fine.length], size = new int[bins];
        for (int i = 0; i < fine.length; i++) {
            bin[i] = Math.max(0, Math.min(bins - 1, (int) (2 * Math.log(Math.max(1, level[i])) / Math.log(2))));
            size[bin[i]]++;
        }
        float[] typical = new float[bins];
        for (int b = 0; b < bins; b++) {
            if (size[b] < 20) continue;
            float[] values = new float[size[b]];
            for (int i = 0, n = 0; i < fine.length; i++) if (bin[i] == b) values[n++] = fine[i];
            Arrays.sort(values);
            typical[b] = values[values.length / 4];
        }
        float[] result = new float[fine.length];
        for (int i = 0; i < fine.length; i++) {
            float value = typical[bin[i]];
            for (int away = 1; value == 0 && away < bins; away++) { // too few cells: nearest brightness that has some
                if (bin[i] + away < bins) value = typical[bin[i] + away];
                if (value == 0 && bin[i] - away >= 0) value = typical[bin[i] - away];
            }
            result[i] = value;
        }
        return result;
    }
}
