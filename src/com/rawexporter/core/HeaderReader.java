package com.rawexporter.core;

import java.io.Closeable;
import java.io.EOFException;
import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;

/** Reads small values from anywhere in a file through a buffer; one by one they are slow on the camera. */
class HeaderReader implements Closeable {
    private final RandomAccessFile in;
    private final long length;
    private final byte[] buffer = new byte[8192];
    private long start, position; // of the buffer, and of the next byte to read
    private int filled;

    HeaderReader(File file) throws IOException {
        in = new RandomAccessFile(file, "r");
        length = in.length();
    }

    @Override
    public void close() throws IOException {
        in.close();
    }

    long length() {
        return length;
    }

    long getFilePointer() {
        return position;
    }

    void seek(long position) {
        this.position = position;
    }

    int readUnsignedByte() throws IOException {
        if (position < start || position >= start + filled) {
            if (position < 0 || position >= length) throw new EOFException();
            // A little from before too, as the values belonging to a list are often on both sides of it.
            start = Math.max(0, position - 1024);
            filled = 0;
            in.seek(start);
            while (start + filled <= position) {
                int read = in.read(buffer, filled, buffer.length - filled);
                if (read < 0) throw new EOFException();
                filled += read;
            }
        }
        return buffer[(int) (position++ - start)] & 0xFF;
    }

    int readUnsignedShort() throws IOException {
        int high = readUnsignedByte();
        return high << 8 | readUnsignedByte();
    }

    int readInt() throws IOException {
        int high = readUnsignedShort();
        return high << 16 | readUnsignedShort();
    }

    void readFully(byte[] out) throws IOException {
        for (int i = 0; i < out.length; i++) out[i] = (byte) readUnsignedByte();
    }
}
