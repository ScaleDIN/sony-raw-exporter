package com.rawexporter.core;

import java.io.EOFException;
import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.util.Date;

/**
 * Finds what the phone needs inside a photo without reading all of it. ARW is TIFF-based: IFD0 has
 * the rotation and points at the preview, the sensor data and the Exif block; IFD1 points at the
 * thumbnail. JPGs hold the same structure in their Exif segment, without preview or sensor data.
 */
public class PhotoInfo {
    private static final int MAX_JPEG = 16 * 1024 * 1024;

    public static class Jpeg {
        public final long offset;
        public final int length;

        Jpeg(long offset, int length) {
            this.offset = offset;
            this.length = length;
        }

        public byte[] read(File file) throws IOException {
            RandomAccessFile in = new RandomAccessFile(file, "r");
            try {
                byte[] data = new byte[length];
                in.seek(offset);
                in.readFully(data);
                return data;
            } finally {
                in.close();
            }
        }
    }

    /** Where the sensor data is and how it is stored. */
    public static class Raw {
        public final long offset, rowBytes;
        public final int rows, width, height;
        /** Sony's 8-bit compression, as opposed to 14 bits in 16. */
        public final boolean packed;
        final long[] curve;
        /** Where Sony's private data is listed, for BlackLevel; 0 if absent. */
        final long privateData;

        Raw(long offset, long rowBytes, int rows, int width, int height, boolean packed, long[] curve, long privateData) {
            this.offset = offset;
            this.rowBytes = rowBytes;
            this.rows = rows;
            this.width = width;
            this.height = height;
            this.packed = packed;
            this.curve = curve;
            this.privateData = privateData;
        }

        /** Sensor pixels per row, a few more than the picture's width. */
        int stride() {
            return (int) (packed ? rowBytes : rowBytes / 2);
        }
    }

    /** Where the camera focused, as Sony cameras note it for their own playback zoom. */
    public static class Focus {
        /** Position as a fraction of the stored, unrotated photo. */
        public final double x, y;

        Focus(double x, double y) {
            this.x = x;
            this.y = y;
        }
    }

    /** The tags of interest from one IFD; 0 when absent. */
    private static class Ifd {
        long width, height, compression, strip, stripBytes, subIfd, exif, orientation;
        long jpegStart, jpegLength, pixelsX, pixelsY, makerNote;
        final long[] focus = new long[4]; // image width and height, focus x and y
        long iso, releaseMode, time, privateData;
        int focusMode = -1, focusArea = -1;
        final long[] curve = new long[4];
        boolean rggb;
        long next;
    }

    /** Embedded images, or null. */
    public Jpeg thumbnail, preview;
    /** Exif orientation, 1 to 8. */
    public int orientation = 1;
    /** Null if there is no sensor data in a supported format. */
    public Raw raw;

    /** Null if the camera didn't record it, or was focused by hand. */
    public Focus focus;
    public boolean manualFocus;
    /** When it was taken, in milliseconds but only to the second; 0 if unknown. */
    public long time;
    /** One of a series with different settings: exposure, white balance or dynamic range. */
    public boolean bracket;
    int iso;

    private final HeaderReader in;
    private boolean little;

    private PhotoInfo(HeaderReader in) {
        this.in = in;
    }

    /** Fields stay null if the file is damaged or of an unknown kind. */
    public static PhotoInfo read(File file) throws IOException {
        HeaderReader in = new HeaderReader(file);
        PhotoInfo info = new PhotoInfo(in);
        try {
            info.parse();
        } catch (EOFException e) {
            // truncated file: keep whatever was found
        } finally {
            in.close();
        }
        return info;
    }

    private void parse() throws IOException {
        long base = tiffBase();
        if (base < 0) return;
        in.seek(base);
        int order = in.readUnsignedShort();
        if (order != 0x4949 && order != 0x4D4D) return;
        little = order == 0x4949;
        if (u16() != 42) return;

        Ifd main = ifd(base, u32());
        if (main.orientation >= 1 && main.orientation <= 8) orientation = (int) main.orientation;
        preview = jpeg(base, main);
        if (main.next != 0) thumbnail = jpeg(base, ifd(base, main.next));
        if (thumbnail == null) thumbnail = preview;
        if (preview == null) preview = thumbnail;
        Ifd exif = main.exif == 0 ? new Ifd() : ifd(base, main.exif);
        if (main.subIfd != 0) raw = sensorData(ifd(base, main.subIfd), exif, little && main.privateData != 0 ? base + main.privateData : 0);
        time = exif.time;
        iso = (int) exif.iso;
        if (exif.makerNote != 0) findFocus(base, exif.makerNote);
    }

    /** Reads Sony's private data (tag numbers and meanings from ExifTool). */
    private void findFocus(long base, long offset) throws IOException {
        in.seek(base + offset);
        boolean named = in.readInt() == 0x534F4E59; // JPGs put "SONY DSC" and padding in front
        Ifd note = ifd(base, named ? offset + 12 : offset);
        bracket = note.releaseMode == 5 || note.releaseMode == 6 || note.releaseMode == 8;
        manualFocus = note.focusMode == 0;
        long width = note.focus[0], height = note.focus[1], x = note.focus[2], y = note.focus[3];
        if (manualFocus || width == 0 || height == 0 || x == 0 && y == 0 || x >= width || y >= height) return;
        // Without a known position the camera writes the centre; believe that only if it was told to focus there.
        boolean centre = Math.abs(2 * x - width) <= 2 && Math.abs(2 * y - height) <= 2;
        boolean spot = note.focusArea == 1 || note.focusArea == 2 || note.focusArea == 3 || note.focusArea == 12;
        if (!centre || spot) focus = new Focus((double) x / width, (double) y / height);
    }

    /** The focus point as a fraction of the photo the right way up, for the web page; "null" without one. */
    String focusJson() {
        if (focus == null) return "null";
        double x = focus.x, y = focus.y;
        double upX = orientation == 6 ? 1 - y : orientation == 8 ? y : orientation == 3 ? 1 - x : x;
        double upY = orientation == 6 ? x : orientation == 8 ? 1 - x : orientation == 3 ? 1 - y : y;
        return "{\"x\":" + upX + ",\"y\":" + upY + "}";
    }

    /** Undoes Sony's byte scrambling, which cubes each value modulo 249. */
    private static int unscramble(int value) {
        for (int i = 0; i < 249; i++) if (i * i * i % 249 == value) return i;
        return value;
    }

    private Raw sensorData(Ifd raw, Ifd exif, long privateData) throws IOException {
        long pixels = raw.width * raw.height;
        boolean packed = raw.compression == 32767 && raw.stripBytes == pixels; // 8 bits per pixel
        boolean plain = raw.compression == 1 && raw.stripBytes == pixels * 2;  // 14 bits in 16
        if (pixels == 0 || !raw.rggb || !(packed || plain) || raw.strip + raw.stripBytes > in.length()) return null;
        // The sensor area is a little larger than the picture.
        boolean cropped = exif.pixelsX > 0 && exif.pixelsX <= raw.width && exif.pixelsY > 0 && exif.pixelsY <= raw.height;
        return new Raw(raw.strip, raw.stripBytes / raw.height, (int) raw.height,
            (int) (cropped ? exif.pixelsX : raw.width), (int) (cropped ? exif.pixelsY : raw.height), packed, raw.curve, privateData);
    }

    /** The same for the web page, which does its own decoding; null without sensor data. */
    String rawJson() {
        if (raw == null) return null;
        return "{\"offset\":" + raw.offset + ",\"stride\":" + raw.rowBytes + ",\"rows\":" + raw.rows
            + ",\"packed\":" + raw.packed + ",\"width\":" + raw.width + ",\"height\":" + raw.height
            + ",\"orientation\":" + orientation
            + ",\"curve\":[" + raw.curve[0] + "," + raw.curve[1] + "," + raw.curve[2] + "," + raw.curve[3] + "]}";
    }

    private Ifd ifd(long base, long offset) throws IOException {
        Ifd ifd = new Ifd();
        in.seek(base + offset);
        int count = u16();
        for (int i = 0; i < count; i++) {
            long entry = base + offset + 2 + 12L * i;
            in.seek(entry);
            int tag = u16(), type = u16();
            long items = u32();
            long value = type == 3 ? u16() : u32();
            switch (tag) {
                case 0x0100: ifd.width = value; break;
                case 0x0101: ifd.height = value; break;
                case 0x0103: ifd.compression = value; break;
                case 0x0111: ifd.strip = value; break;
                case 0x0112: ifd.orientation = value; break;
                case 0x0117: ifd.stripBytes = value; break;
                case 0x014A: ifd.subIfd = value; break;
                case 0x0201: ifd.jpegStart = value; break;
                case 0x0202: ifd.jpegLength = value; break;
                case 0x8769: ifd.exif = value; break;
                case 0xC634: ifd.privateData = items == 4 ? value : 0; break;
                case 0x8827: ifd.iso = value; break;
                case 0xB049: ifd.releaseMode = value; break;
                case 0x9003: // "2026:12:23 09:41:28"
                    if (type != 2 || items != 20) break;
                    in.seek(entry + 8);
                    in.seek(base + u32());
                    byte[] text = new byte[19];
                    in.readFully(text);
                    ifd.time = time(new String(text, "US-ASCII"));
                    break;
                case 0x927C: ifd.makerNote = value; break;
                case 0xA002: ifd.pixelsX = value; break;
                case 0xA003: ifd.pixelsY = value; break;
                case 0x828E:
                    in.seek(entry + 8);
                    ifd.rggb = items == 4 && in.readInt() == 0x00010102;
                    break;
                case 0x7010: // Sony tone curve: four 16-bit values, stored elsewhere
                    if (type != 3 || items != 4) break;
                    in.seek(entry + 8);
                    in.seek(base + u32());
                    for (int j = 0; j < 4; j++) ifd.curve[j] = u16();
                    break;
                case 0x2027: // Sony focus location
                    if (type != 3 || items != 4) break;
                    in.seek(entry + 8);
                    in.seek(base + u32());
                    for (int j = 0; j < 4; j++) ifd.focus[j] = u16();
                    break;
                case 0x9402: // Sony focus settings, scrambled
                    if (items < 0x18) break;
                    in.seek(entry + 8);
                    in.seek(base + u32() + 0x16);
                    ifd.focusMode = unscramble(in.readUnsignedByte()) & 0x7F;
                    ifd.focusArea = unscramble(in.readUnsignedByte());
                    break;
                default:
            }
        }
        in.seek(base + offset + 2 + 12L * count);
        ifd.next = u32();
        return ifd;
    }

    @SuppressWarnings("deprecation") // much quicker than SimpleDateFormat, and only differences matter
    private static long time(String text) {
        int[] parts = new int[6];
        try {
            for (int i = 0; i < 6; i++) parts[i] = Integer.parseInt(text.substring(i == 0 ? 0 : 3 * i + 2, 3 * i + 4));
        } catch (NumberFormatException e) {
            return 0;
        }
        if (parts[1] == 0) return 0; // the clock was never set
        return Date.UTC(parts[0] - 1900, parts[1] - 1, parts[2], parts[3], parts[4], parts[5]);
    }

    private Jpeg jpeg(long base, Ifd ifd) throws IOException {
        long offset = base + ifd.jpegStart;
        if (ifd.jpegStart == 0 || ifd.jpegLength < 4 || ifd.jpegLength > MAX_JPEG
            || offset + ifd.jpegLength > in.length()) return null;
        in.seek(offset);
        return in.readUnsignedShort() == 0xFFD8 ? new Jpeg(offset, (int) ifd.jpegLength) : null;
    }

    /** Offset of the TIFF header: 0 for an ARW, inside the Exif segment for a JPG, -1 if none. */
    private long tiffBase() throws IOException {
        in.seek(0);
        if (in.readUnsignedShort() != 0xFFD8) return 0;
        while (true) {
            int marker = in.readUnsignedShort();
            if ((marker & 0xFF00) != 0xFF00 || marker == 0xFFDA) return -1;
            int length = in.readUnsignedShort();
            long next = in.getFilePointer() + length - 2;
            if (marker == 0xFFE1 && length >= 8 && in.readInt() == 0x45786966 && in.readUnsignedShort() == 0)
                return in.getFilePointer();
            in.seek(next);
        }
    }

    /** An Exif segment holding only the rotation; embedded JPEGs lack one, so browsers show them sideways. */
    static byte[] orientationSegment(int orientation) {
        return new byte[] {(byte) 0xFF, (byte) 0xE1, 0, 34, 'E', 'x', 'i', 'f', 0, 0,
            'M', 'M', 0, 42, 0, 0, 0, 8, 0, 1,
            0x01, 0x12, 0, 3, 0, 0, 0, 1, 0, (byte) orientation, 0, 0,
            0, 0, 0, 0};
    }

    private int u16() throws IOException {
        int value = in.readUnsignedShort();
        return little ? (value >> 8) | ((value & 0xFF) << 8) : value;
    }

    private long u32() throws IOException {
        int value = in.readInt();
        return (little ? Integer.reverseBytes(value) : value) & 0xFFFFFFFFL;
    }
}
