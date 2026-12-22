package com.rawexporter.core;

import java.io.ByteArrayOutputStream;
import java.io.UnsupportedEncodingException;

/** QR code generator: text as bytes, error correction level M, versions 1 to 10 (213 bytes). */
public class QrCode {
    private static final int[] ECC_PER_BLOCK = {0, 10, 16, 26, 18, 24, 16, 18, 22, 22, 26};
    private static final int[] BLOCKS = {0, 1, 1, 1, 2, 2, 4, 4, 4, 5, 5};
    private static final int[][] ALIGNMENT = {{}, {}, {6, 18}, {6, 22}, {6, 26}, {6, 30}, {6, 34},
        {6, 22, 38}, {6, 24, 42}, {6, 26, 46}, {6, 28, 50}};

    private final int version;
    private final int size;
    private boolean[][] dark;
    private boolean[][] reserved;

    /** The text for a "join this Wi-Fi" code. */
    public static String wifi(String ssid, String password) {
        return "WIFI:T:WPA;S:" + escape(ssid) + ";P:" + escape(password) + ";;";
    }

    private static String escape(String value) {
        return value.replaceAll("([\\\\;,:\"])", "\\\\$1");
    }

    /** Returns [row][column], true for dark, without the light border the code needs around it. */
    public static boolean[][] encode(String text) {
        byte[] data;
        try {
            data = text.getBytes("UTF-8");
        } catch (UnsupportedEncodingException e) {
            throw new AssertionError(e);
        }
        for (int version = 1; version <= 10; version++) {
            int capacity = rawBytes(version) - ECC_PER_BLOCK[version] * BLOCKS[version];
            if (4 + (version < 10 ? 8 : 16) + data.length * 8 <= capacity * 8)
                return new QrCode(version).build(data, capacity);
        }
        throw new IllegalArgumentException("Text too long");
    }

    private QrCode(int version) {
        this.version = version;
        this.size = version * 4 + 17;
    }

    private static int rawBytes(int version) {
        int bits = (16 * version + 128) * version + 64;
        if (version >= 2) {
            int n = version / 7 + 2;
            bits -= (25 * n - 10) * n - 55;
            if (version >= 7) bits -= 36;
        }
        return bits / 8;
    }

    private boolean[][] build(byte[] data, int capacity) {
        byte[] codewords = interleave(pack(data, capacity));
        boolean[][] best = null;
        int lowest = Integer.MAX_VALUE;
        for (int mask = 0; mask < 8; mask++) {
            dark = new boolean[size][size];
            reserved = new boolean[size][size];
            drawPatterns(mask);
            drawData(codewords, mask);
            int penalty = penalty();
            if (penalty < lowest) {
                lowest = penalty;
                best = dark;
            }
        }
        return best;
    }

    /** Mode, length, data and padding. */
    private byte[] pack(byte[] data, int capacity) {
        byte[] out = new byte[capacity];
        int at = put(out, 0, 4, 4);
        at = put(out, at, data.length, version < 10 ? 8 : 16);
        for (byte b : data) at = put(out, at, b & 0xFF, 8);
        at = Math.min(at + 4, capacity * 8);
        for (int i = (at + 7) / 8, pad = 0xEC; i < capacity; i++, pad ^= 0xEC ^ 0x11) out[i] = (byte) pad;
        return out;
    }

    private static int put(byte[] out, int at, int value, int bits) {
        for (int i = bits - 1; i >= 0; i--, at++)
            if ((value >> i & 1) != 0) out[at / 8] |= 0x80 >> at % 8;
        return at;
    }

    /** Splits the data into blocks, adds error correction and mixes them as the standard requires. */
    private byte[] interleave(byte[] data) {
        int blocks = BLOCKS[version], ecc = ECC_PER_BLOCK[version];
        int shortLength = data.length / blocks, shortBlocks = blocks - data.length % blocks;
        byte[] divisor = divisor(ecc);
        byte[][] parts = new byte[blocks][], checks = new byte[blocks][];
        for (int i = 0, at = 0; i < blocks; i++) {
            parts[i] = new byte[shortLength + (i < shortBlocks ? 0 : 1)];
            System.arraycopy(data, at, parts[i], 0, parts[i].length);
            at += parts[i].length;
            checks[i] = remainder(parts[i], divisor);
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (int i = 0; i <= shortLength; i++)
            for (byte[] part : parts) if (i < part.length) out.write(part[i]);
        for (int i = 0; i < ecc; i++)
            for (byte[] check : checks) out.write(check[i]);
        return out.toByteArray();
    }

    private static byte[] divisor(int degree) {
        byte[] result = new byte[degree];
        result[degree - 1] = 1;
        int root = 1;
        for (int i = 0; i < degree; i++) {
            for (int j = 0; j < degree; j++) {
                result[j] = (byte) multiply(result[j] & 0xFF, root);
                if (j + 1 < degree) result[j] ^= result[j + 1];
            }
            root = multiply(root, 2);
        }
        return result;
    }

    private static byte[] remainder(byte[] data, byte[] divisor) {
        byte[] result = new byte[divisor.length];
        for (byte b : data) {
            int factor = (b ^ result[0]) & 0xFF;
            System.arraycopy(result, 1, result, 0, result.length - 1);
            result[result.length - 1] = 0;
            for (int i = 0; i < result.length; i++) result[i] ^= multiply(divisor[i] & 0xFF, factor);
        }
        return result;
    }

    /** Multiplication in the field GF(2^8) with polynomial 0x11D. */
    private static int multiply(int x, int y) {
        int z = 0;
        for (int i = 7; i >= 0; i--) {
            z = (z << 1) ^ ((z >>> 7) * 0x11D);
            z ^= (y >>> i & 1) * x;
        }
        return z;
    }

    private void set(int x, int y, boolean isDark) {
        dark[y][x] = isDark;
        reserved[y][x] = true;
    }

    private void drawPatterns(int mask) {
        for (int i = 0; i < size; i++) {
            set(6, i, i % 2 == 0);
            set(i, 6, i % 2 == 0);
        }
        finder(3, 3);
        finder(size - 4, 3);
        finder(3, size - 4);
        int[] centres = ALIGNMENT[version];
        int last = centres.length - 1;
        for (int i = 0; i <= last; i++) {
            for (int j = 0; j <= last; j++) {
                if ((i == 0 && j == 0) || (i == 0 && j == last) || (i == last && j == 0)) continue;
                for (int dy = -2; dy <= 2; dy++)
                    for (int dx = -2; dx <= 2; dx++)
                        set(centres[i] + dx, centres[j] + dy, Math.max(Math.abs(dx), Math.abs(dy)) != 1);
            }
        }
        // Format: level M is 0, so the five data bits are just the mask number.
        int bits = (mask << 10 | checksum(mask, 10, 0x537)) ^ 0x5412;
        for (int i = 0; i <= 5; i++) set(8, i, bit(bits, i));
        set(8, 7, bit(bits, 6));
        set(8, 8, bit(bits, 7));
        set(7, 8, bit(bits, 8));
        for (int i = 9; i < 15; i++) set(14 - i, 8, bit(bits, i));
        for (int i = 0; i < 8; i++) set(size - 1 - i, 8, bit(bits, i));
        for (int i = 8; i < 15; i++) set(8, size - 15 + i, bit(bits, i));
        set(8, size - 8, true);
        if (version >= 7) {
            int info = version << 12 | checksum(version, 12, 0x1F25);
            for (int i = 0; i < 18; i++) {
                int a = size - 11 + i % 3, b = i / 3;
                set(a, b, bit(info, i));
                set(b, a, bit(info, i));
            }
        }
    }

    private void finder(int cx, int cy) {
        for (int dy = -4; dy <= 4; dy++) {
            for (int dx = -4; dx <= 4; dx++) {
                int x = cx + dx, y = cy + dy, ring = Math.max(Math.abs(dx), Math.abs(dy));
                if (x >= 0 && x < size && y >= 0 && y < size) set(x, y, ring != 2 && ring != 4);
            }
        }
    }

    private static int checksum(int value, int bits, int polynomial) {
        int rest = value;
        for (int i = 0; i < bits; i++) rest = (rest << 1) ^ ((rest >>> (bits - 1)) * polynomial);
        return rest;
    }

    private static boolean bit(int value, int index) {
        return (value >> index & 1) != 0;
    }

    /** Fills the free modules in two-wide columns, zigzagging up and down from the right. */
    private void drawData(byte[] codewords, int mask) {
        int at = 0;
        for (int right = size - 1; right >= 1; right -= 2) {
            if (right == 6) right = 5;
            boolean upward = (right + 1 & 2) == 0;
            for (int i = 0; i < size; i++) {
                int y = upward ? size - 1 - i : i;
                for (int x = right; x >= right - 1; x--) {
                    if (reserved[y][x]) continue;
                    boolean value = at < codewords.length * 8 && bit(codewords[at / 8], 7 - at % 8);
                    at++;
                    dark[y][x] = value ^ masked(mask, x, y);
                }
            }
        }
    }

    private static boolean masked(int mask, int x, int y) {
        switch (mask) {
            case 0: return (x + y) % 2 == 0;
            case 1: return y % 2 == 0;
            case 2: return x % 3 == 0;
            case 3: return (x + y) % 3 == 0;
            case 4: return (x / 3 + y / 2) % 2 == 0;
            case 5: return x * y % 2 + x * y % 3 == 0;
            case 6: return (x * y % 2 + x * y % 3) % 2 == 0;
            default: return ((x + y) % 2 + x * y % 3) % 2 == 0;
        }
    }

    /** Scores how hard the pattern would be to scan; the mask with the lowest score is used. */
    private int penalty() {
        int score = 0, total = 0;
        for (int i = 0; i < size; i++) {
            for (int turn = 0; turn < 2; turn++) {
                int run = 0, history = 0;
                for (int j = 0; j < size; j++) {
                    boolean now = turn == 0 ? dark[i][j] : dark[j][i];
                    boolean before = j > 0 && (turn == 0 ? dark[i][j - 1] : dark[j - 1][i]);
                    run = j > 0 && now == before ? run + 1 : 1;
                    if (run == 5) score += 3;
                    else if (run > 5) score++;
                    history = (history << 1 | (now ? 1 : 0)) & 0x7FF;
                    if (j >= 10 && (history == 0x05D || history == 0x5D0)) score += 40; // looks like a finder
                }
            }
            for (int j = 0; j < size; j++) {
                if (dark[i][j]) total++;
                if (i > 0 && j > 0 && dark[i][j] == dark[i - 1][j] && dark[i][j] == dark[i][j - 1]
                    && dark[i][j] == dark[i - 1][j - 1]) score += 3;
            }
        }
        return score + Math.abs(total * 20 - size * size * 10) / (size * size) * 10;
    }
}
