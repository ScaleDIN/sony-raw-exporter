package com.rawexporter.core;

import java.io.Closeable;
import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;

/** Decodes small areas straight from a Sony RAW's sensor data. Not thread-safe. */
public class RawImage implements Closeable {
    private static final int BINS = 4096; // brightness steps, on the sensor's 14-bit scale divided by 4

    private final PhotoInfo.Raw raw;
    private final RandomAccessFile in;
    private final int[] curve = new int[4096];
    /** Brightness to screen colour, already shifted into place for each channel. */
    private final int[] red = new int[BINS], green = new int[BINS], blue = new int[BINS];
    private byte[] line = new byte[0];

    public RawImage(File file, PhotoInfo.Raw raw) throws IOException {
        this.raw = raw;
        in = new RandomAccessFile(file, "r");
        // Sony's compressed values are expanded with a curve of five straight pieces.
        int[] stops = {0, (int) raw.curve[0] >> 2 & 0xFFF, (int) raw.curve[1] >> 2 & 0xFFF,
            (int) raw.curve[2] >> 2 & 0xFFF, (int) raw.curve[3] >> 2 & 0xFFF, 4095};
        for (int i = 0; i < 5; i++)
            for (int j = stops[i] + 1; j <= stops[i + 1]; j++) curve[j] = curve[j - 1] + (1 << i);
    }

    @Override
    public void close() throws IOException {
        in.close();
    }

    /**
     * Makes the output look like the camera's own preview, by matching each colour's brightness
     * distribution over sample rows to that of the preview's pixels (0xRRGGBB).
     */
    public void matchColours(int[] preview) throws IOException {
        int[][] counts = new int[3][BINS];
        int samples = 16, width = raw.width & ~1;
        int[] values = new int[2 * width];
        for (int i = 0; i < samples; i++) {
            readArea(0, (int) ((i + 0.5) * raw.height / samples) & ~1, width, 2, values);
            for (int x = 0; x < width; x += 6) {
                counts[0][bin(values[x])]++;
                counts[1][bin(values[x + 1])]++;
                counts[2][bin(values[width + x + 1])]++;
            }
        }
        int[][] maps = {red, green, blue};
        for (int channel = 0; channel < 3; channel++) {
            int shift = 16 - 8 * channel;
            int[] target = new int[256];
            for (int pixel : preview) target[pixel >> shift & 0xFF]++;
            long total = 0;
            for (int count : counts[channel]) total += count;
            double seen = 0, reached = target[0];
            int level = 0;
            for (int i = 0; i < BINS; i++) {
                double middle = (seen + counts[channel][i] / 2.0) / total * preview.length;
                seen += counts[channel][i];
                while (level < 255 && reached < middle) reached += target[++level];
                maps[channel][i] = level << shift;
            }
        }
    }

    private static int bin(int value) {
        return value >= 4 * BINS ? BINS - 1 : value >> 2;
    }

    /** 0xFFRRGGBB pixels at full size. */
    public int[] full(int left, int top, int width, int height) throws IOException {
        // One extra pixel all round, mirrored at the edges, to interpolate the missing colours.
        int x0 = Math.max(0, left - 1), y0 = Math.max(0, top - 1);
        int w = Math.min(raw.stride(), left + width + 1) - x0, h = Math.min(raw.rows, top + height + 1) - y0;
        int[] v = new int[w * h];
        readArea(x0, y0, w, h, v);
        int[] out = new int[width * height];
        for (int y = 0, o = 0; y < height; y++) {
            int row = top + y - y0, here = row * w;
            int up = row > 0 ? here - w : here + w, down = row + 1 < h ? here + w : here - w;
            boolean blueRow = (top + y & 1) != 0;
            for (int x = 0; x < width; x++, o++) {
                int c = left + x - x0;
                int l = c > 0 ? c - 1 : c + 1, r = c + 1 < w ? c + 1 : c - 1;
                int own = v[here + c];
                int beside = v[here + l] + v[here + r] >> 1, above = v[up + c] + v[down + c] >> 1;
                int rr, gg, bb;
                if ((top + y ^ left + x) % 2 != 0) { // green pixel
                    gg = own;
                    rr = blueRow ? above : beside;
                    bb = blueRow ? beside : above;
                } else {
                    gg = beside + above >> 1;
                    int corners = v[up + l] + v[up + r] + v[down + l] + v[down + r] >> 2;
                    rr = blueRow ? corners : own;
                    bb = blueRow ? own : corners;
                }
                out[o] = 0xFF000000 | red[bin(rr)] | green[bin(gg)] | blue[bin(bb)];
            }
        }
        return out;
    }

    /** Half size: each group of 2x2 sensor pixels makes one pixel. Position and size are in half-size pixels. */
    public int[] half(int left, int top, int width, int height) throws IOException {
        int w = width * 2;
        int[] v = new int[w * height * 2];
        readArea(left * 2, top * 2, w, height * 2, v);
        int[] out = new int[width * height];
        for (int y = 0, o = 0; y < height; y++) {
            for (int a = y * 2 * w, end = a + w; a < end; a += 2, o++)
                out[o] = 0xFF000000 | red[bin(v[a])] | green[bin(v[a + 1] + v[a + w] >> 1)] | blue[bin(v[a + w + 1])];
        }
        return out;
    }

    /** Linear 14-bit sensor values. */
    void readArea(int left, int top, int width, int height, int[] out) throws IOException {
        // Compressed data comes in groups of 32 pixels: 16 bytes for the even ones, 16 for the odd.
        int first = left & ~31, last = Math.min(raw.stride(), left + width + 31 & ~31);
        int bytes = raw.packed ? last - first : width * 2;
        if (line.length < bytes) line = new byte[bytes];
        byte[] data = line;
        int[] group = new int[32];
        for (int y = 0; y < height; y++) {
            long start = raw.offset + (top + y) * raw.rowBytes;
            int o = y * width;
            if (!raw.packed) {
                in.seek(start + left * 2L);
                in.readFully(data, 0, bytes);
                for (int x = 0; x < width; x++) out[o + x] = data[2 * x] & 0xFF | (data[2 * x + 1] & 0xFF) << 8;
                continue;
            }
            in.seek(start + first);
            in.readFully(data, 0, bytes);
            for (int at = 0; at + 32 <= bytes; at += 32) {
                unpack(data, at, group, 0, 2);
                unpack(data, at + 16, group, 1, 2);
                int x = first + at - left;
                int from = Math.max(0, -x), to = Math.min(32, width - x);
                for (int i = from; i < to; i++) out[o + x + i] = group[i];
            }
        }
    }

    /**
     * The green values of whole rows, every step rows from an even row on, 16 per 32 sensor pixels. In even rows green
     * pixel i is at x = 2i + 1, in odd rows at 2i. Much quicker than readArea, as red and blue stay packed.
     */
    void readGreen(int top, int step, int groups, int height, int[] out) throws IOException {
        int bytes = groups * (raw.packed ? 32 : 64);
        if (line.length < bytes) line = new byte[bytes];
        byte[] data = line;
        for (int y = 0; y < height; y++) {
            in.seek(raw.offset + (top + y * step) * raw.rowBytes);
            in.readFully(data, 0, bytes);
            int o = y * groups * 16, odd = y * step & 1;
            if (raw.packed) {
                for (int at = odd == 0 ? 16 : 0; at < bytes; at += 32, o += 16) unpack(data, at, out, o, 1);
            } else {
                for (int at = odd == 0 ? 2 : 0; at < bytes; at += 4) out[o++] = data[at] & 0xFF | (data[at + 1] & 0xFF) << 8;
            }
        }
    }

    /** One 16-byte block: the largest and smallest value, where they are, and 7-bit steps for the rest. */
    private void unpack(byte[] data, int at, int[] out, int position, int spacing) {
        int[] curve = this.curve;
        int head = data[at] & 0xFF | (data[at + 1] & 0xFF) << 8 | (data[at + 2] & 0xFF) << 16 | data[at + 3] << 24;
        int max = head & 0x7FF, min = head >>> 11 & 0x7FF, maxAt = head >>> 22 & 15, minAt = head >>> 26 & 15;
        int shift = 0;
        while (shift < 4 && 0x80 << shift <= max - min) shift++;
        for (int i = 0, bit = 30; i < 16; i++, position += spacing) {
            int value;
            if (i == maxAt) value = max;
            else if (i == minAt) value = min;
            else {
                int b = at + (bit >> 3), offset = bit & 7;
                int pair = data[b] & 0xFF;
                if (offset > 1) pair |= (data[b + 1] & 0xFF) << 8;
                value = ((pair >> offset & 0x7F) << shift) + min;
                if (value > 0x7FF) value = 0x7FF;
                bit += 7;
            }
            out[position] = curve[value << 1];
        }
    }
}
