package com.rawexporter.core;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

/** Finds the shots of one burst and compares how sharp they are, which only makes sense within the same scene. */
public class Burst {
    private static final int MOST = 100; // about 100 KB of measurements each

    public static class Frame {
        public final String path;
        /** Sharpness compared to the best frame, 0 to 100; -1 if it couldn't be measured. */
        public int percent = -1;
        final File file;
        final PhotoInfo info;
        RawAnalysis.Detail detail;

        Frame(String path, File file, PhotoInfo info) {
            this.path = path;
            this.file = file;
            this.info = info;
        }
    }

    /** Whether two neighbouring shots belong together: at most a second apart, with nothing changed on purpose. */
    public static boolean together(PhotoInfo a, PhotoInfo b) {
        return a != null && b != null && a.raw != null && b.raw != null && a.time > 0 && b.time > 0
            && Math.abs(a.time - b.time) <= 1000 && !a.bracket && !b.bracket
            && a.raw.width == b.raw.width && a.raw.height == b.raw.height;
    }

    /** The burst around a shot, in the list's order; just that shot, or nothing, if there is none. */
    public static List<Frame> find(Catalog catalog, List<String> shots, int index, AtomicBoolean cancelled) {
        List<Frame> frames = new ArrayList<Frame>();
        Frame start = read(catalog, shots.get(index));
        if (start == null) return frames;
        frames.add(start);
        for (int step = -1; step <= 1; step += 2) {
            Frame last = start;
            for (int i = index + step; i >= 0 && i < shots.size() && frames.size() < MOST && !cancelled.get(); i += step) {
                Frame next = read(catalog, shots.get(i));
                if (next == null || !together(last.info, next.info)) break;
                if (step < 0) frames.add(0, next);
                else frames.add(next);
                last = next;
            }
        }
        return frames;
    }

    private static Frame read(Catalog catalog, String path) {
        try {
            File file = catalog.resolve(path);
            return file == null ? null : new Frame(path, file, PhotoInfo.read(file));
        } catch (IOException e) {
            return null;
        }
    }

    private final List<Frame> frames;

    public Burst(List<Frame> frames) {
        this.frames = frames;
    }

    /** Measures one frame; call for each of them, then rank. */
    public void measure(Frame frame, AtomicBoolean cancelled) {
        try {
            frame.detail = RawAnalysis.detail(frame.file, frame.info.raw, cancelled);
        } catch (IOException e) {
            // stays unmeasured
        } catch (OutOfMemoryError e) {
            // likewise
        }
    }

    /**
     * Sets every percentage and sorts the sharpest first. Returns false if there is too little detail to tell.
     *
     * Blur lowers the change between neighbouring pixels everywhere, so this averages its logarithm over the whole
     * picture. Without the logarithm a few strong edges would decide, and those come and go between the sampled
     * rows as the camera moves. Judging only the area around the focus point has the same problem.
     */
    public boolean rank() {
        List<Frame> measured = new ArrayList<Frame>();
        boolean sameIso = true;
        for (Frame frame : frames) {
            if (frame.detail == null) continue;
            measured.add(frame);
            sameIso &= frame.info.iso == measured.get(0).info.iso;
        }
        if (measured.size() < 2) return false;

        // Fine detail can pass for noise, so the lowest estimate in the burst is the best one, if ISO stayed the same.
        float[] lowest = new float[RawAnalysis.BINS];
        for (Frame frame : measured) {
            for (int b = 0; b < lowest.length; b++) {
                float own = frame.detail.noise[b];
                if (own > 0 && (lowest[b] == 0 || own < lowest[b])) lowest[b] = own;
            }
        }
        float[][] noise = new float[measured.size()][];
        double[] typical = new double[noise.length];
        for (int i = 0; i < noise.length; i++) {
            RawAnalysis.Detail detail = measured.get(i).detail;
            noise[i] = RawAnalysis.fillGaps(sameIso ? lowest : detail.noise);
            double[] relative = new double[detail.level.length];
            for (int j = 0; j < relative.length; j++) relative[j] = noise[i][RawAnalysis.bin(detail.level[j])] / square(detail.level[j]);
            typical[i] = median(relative);
        }
        // Added to every cell, so that featureless ones count the same in each frame instead of adding chance.
        double floor = 0.3 * median(typical);

        double[] score = new double[noise.length];
        double best = Double.NEGATIVE_INFINITY, detailed = 0;
        for (int i = 0; i < score.length; i++) {
            RawAnalysis.Detail detail = measured.get(i).detail;
            int cells = detail.level.length, clear = 0;
            for (int j = 0; j < cells; j++) {
                float expected = noise[i][RawAnalysis.bin(detail.level[j])], extra = Math.max(0, detail.change[j] - expected);
                score[i] += Math.log(extra / square(detail.level[j]) + floor + 1e-12) / cells;
                if (extra > expected) clear++;
            }
            best = Math.max(best, score[i]);
            detailed = Math.max(detailed, (double) clear / cells);
        }
        if (detailed < 0.03) return false;
        // Featureless cells are the same in every frame. Leave them out of the difference, or bad frames look fine;
        // but not without limit, as chance would show when there is little detail.
        double spread = 1 / Math.max(0.15, detailed);
        for (int i = 0; i < score.length; i++) measured.get(i).percent = (int) Math.round(100 * Math.exp(spread * (score[i] - best)));
        final Map<Frame, Double> scores = new HashMap<Frame, Double>();
        for (int i = 0; i < score.length; i++) scores.put(measured.get(i), score[i]);
        Collections.sort(frames, new Comparator<Frame>() {
            @Override
            public int compare(Frame a, Frame b) {
                Double left = scores.get(a), right = scores.get(b);
                return left == null || right == null ? (left == null ? 1 : 0) - (right == null ? 1 : 0) : right.compareTo(left);
            }
        });
        return true;
    }

    /** Of the brightness, which is kept away from 0. */
    private static double square(float level) {
        double value = Math.max(30, level);
        return value * value;
    }

    /** Sorts the values. */
    private static double median(double[] values) {
        Arrays.sort(values);
        return values[values.length / 2];
    }
}
