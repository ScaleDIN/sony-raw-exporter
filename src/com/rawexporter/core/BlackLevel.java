package com.rawexporter.core;

import java.io.File;
import java.io.IOException;

/**
 * The sensor value that stands for black: 800 on the RX100 V, 512 on the RX1R II. Sony keeps it in a scrambled
 * block of private data (layout and unscrambling as in dcraw and ExifTool).
 */
class BlackLevel {
    private static final int USUAL = 512;

    /** The place is that of the list pointing at the block; 0 if there is none. */
    static int read(File file, long place) throws IOException {
        if (place == 0) return USUAL;
        HeaderReader in = new HeaderReader(file);
        try {
            long start = 0, length = 0, key = 0;
            in.seek(place);
            int count = u16(in);
            for (int i = 0; i < count && i < 100; i++) {
                int tag = u16(in);
                in.seek(in.getFilePointer() + 6);
                long value = Integer.reverseBytes(in.readInt()) & 0xFFFFFFFFL;
                if (tag == 0x7200) start = value;
                else if (tag == 0x7201) length = value;
                else if (tag == 0x7221) key = value;
            }
            if (start == 0 || length < 16 || length > 1 << 20 || start + length > in.length()) return USUAL;
            byte[] data = new byte[(int) length & ~3];
            in.seek(start);
            in.readFully(data);
            unscramble(data, (int) key);
            for (int at = 2, end = Math.min(data.length - 12, 2 + 12 * u16(data, 0)); at <= end; at += 12) {
                if (u16(data, at) != 0x7310 || u16(data, at + 2) != 3) continue;
                long values = (u16(data, at + 8) | (long) u16(data, at + 10) << 16) - start;
                if (values < 0 || values + 2 > data.length) return USUAL;
                int black = u16(data, (int) values);
                return black > 0 && black < 4096 ? black : USUAL;
            }
            return USUAL;
        } catch (java.io.EOFException e) {
            return USUAL;
        } finally {
            in.close();
        }
    }

    private static void unscramble(byte[] data, int key) {
        int[] pad = new int[128];
        for (int i = 0; i < 4; i++) pad[i] = key = key * 48828125 + 1;
        pad[3] = pad[3] << 1 | (pad[0] ^ pad[2]) >>> 31;
        for (int i = 4; i < 127; i++) pad[i] = (pad[i - 4] ^ pad[i - 2]) << 1 | (pad[i - 3] ^ pad[i - 1]) >>> 31;
        for (int i = 0; i < 127; i++) pad[i] = Integer.reverseBytes(pad[i]);
        for (int at = 0, i = 127; at < data.length; at += 4, i++) {
            int mask = pad[i & 127] = pad[i + 1 & 127] ^ pad[i + 65 & 127];
            for (int b = 0; b < 4; b++) data[at + b] ^= (byte) (mask >>> 8 * b);
        }
    }

    private static int u16(HeaderReader in) throws IOException {
        int low = in.readUnsignedByte();
        return low | in.readUnsignedByte() << 8;
    }

    private static int u16(byte[] data, int at) {
        return data[at] & 0xFF | (data[at + 1] & 0xFF) << 8;
    }
}
