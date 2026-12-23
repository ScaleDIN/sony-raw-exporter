package com.rawexporter.core;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URLDecoder;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * Small read-only HTTP server for the photos in a Catalog. Only GET and HEAD exist, so nothing on
 * the card can be changed through it. Avoids APIs newer than Android 2.3.
 *
 *   /                              the web page
 *   /api/folders                   ["101MSDCF", ...]
 *   /api/files?dir=101MSDCF        [{"path", "name", "size", "time"}, ...]
 *   /api/picked                    the same, for the photos picked on the camera
 *   /thumb/DIR/FILE  /preview/DIR/FILE   embedded JPEGs
 *   /focus/DIR/FILE                where the camera focused, or null
 *   /raw/DIR/FILE                  where the sensor data is, for the 100% view
 *   /file/DIR/FILE                 the original, as a download (resumable)
 *   /photo/DIR/FILE                the same, labelled as an image so iOS Shortcuts can save it to Photos
 *   /zip?f=DIR/FILE&f=...          several originals in one uncompressed zip
 */
public class PhotoServer {
    private static final int MAX_HEADER = 64 * 1024;
    private static final int BUFFER = 64 * 1024;
    // Old zip format limit (4 GiB), with room for the zip's own headers.
    private static final long MAX_ZIP = 0xFFFFFFFFL - 16 * 1024 * 1024;

    private final Catalog catalog;
    private final byte[] page;
    private final Set<Socket> clients = Collections.synchronizedSet(new HashSet<Socket>());
    private volatile List<String> picked = Collections.emptyList();
    private ServerSocket listener;
    private ExecutorService workers;

    public PhotoServer(Catalog catalog, byte[] page) {
        this.catalog = catalog;
        this.page = page;
    }

    /** The list must not be changed afterwards. */
    public void setPicked(List<String> paths) {
        picked = paths;
    }

    public synchronized void start(int port) throws IOException {
        final ServerSocket socket = new ServerSocket();
        socket.setReuseAddress(true);
        try {
            socket.bind(new InetSocketAddress(port));
        } catch (IOException e) {
            socket.close();
            throw e;
        }
        final ExecutorService pool = Executors.newFixedThreadPool(8);
        listener = socket;
        workers = pool;
        Thread thread = new Thread("photo-server") {
            @Override
            public void run() {
                acceptLoop(socket, pool);
            }
        };
        thread.setDaemon(true);
        thread.start();
    }

    public synchronized int getPort() {
        return listener.getLocalPort();
    }

    public synchronized void stop() {
        if (listener == null) return;
        closeQuietly(listener);
        workers.shutdownNow();
        synchronized (clients) {
            for (Socket client : clients) closeQuietly(client);
        }
        listener = null;
        workers = null;
    }

    private void acceptLoop(ServerSocket socket, ExecutorService pool) {
        while (!socket.isClosed()) {
            final Socket client;
            try {
                client = socket.accept();
            } catch (IOException e) {
                continue; // closed by stop(), or one failed connection
            }
            clients.add(client);
            try {
                pool.execute(new Runnable() {
                    @Override
                    public void run() {
                        try {
                            handle(client);
                        } catch (IOException e) {
                            // The phone went away or cancelled; it will retry if it wants to.
                        } finally {
                            clients.remove(client);
                            closeQuietly(client);
                        }
                    }
                });
            } catch (RuntimeException e) { // pool already shut down
                clients.remove(client);
                closeQuietly(client);
            }
        }
    }

    private void handle(Socket client) throws IOException {
        client.setSoTimeout(15000);
        client.setTcpNoDelay(true);
        InputStream in = new BufferedInputStream(client.getInputStream());
        Response out = new Response(new BufferedOutputStream(client.getOutputStream(), BUFFER));

        int[] budget = {MAX_HEADER};
        String requestLine = readLine(in, budget);
        if (requestLine == null) return;
        Map<String, String> headers = new HashMap<String, String>();
        String line;
        while ((line = readLine(in, budget)) != null && line.length() > 0) {
            int colon = line.indexOf(':');
            if (colon > 0)
                headers.put(line.substring(0, colon).trim().toLowerCase(Locale.US), line.substring(colon + 1).trim());
        }
        if (line == null) return;

        String[] request = requestLine.split(" ");
        if (request.length != 3) {
            out.error("400 Bad Request", "Bad request");
            return;
        }
        out.head = request[0].equals("HEAD");
        if (!out.head && !request[0].equals("GET")) {
            out.error("405 Method Not Allowed", "Read-only server");
            return;
        }
        int question = request[1].indexOf('?');
        String path = question < 0 ? request[1] : request[1].substring(0, question);
        String query = question < 0 ? "" : request[1].substring(question + 1);
        route(path, query, headers, out);
    }

    private void route(String path, String query, Map<String, String> headers, Response out) throws IOException {
        if (path.equals("/")) {
            out.bytes("text/html; charset=utf-8", page);
        } else if (path.equals("/api/folders")) {
            out.bytes("application/json", catalog.foldersJson().getBytes("UTF-8"));
        } else if (path.equals("/api/picked")) {
            out.bytes("application/json", catalog.describe(picked).getBytes("UTF-8"));
        } else if (path.equals("/api/files")) {
            List<String> dirs = parameters(query, "dir");
            String json = dirs.isEmpty() ? null : catalog.filesJson(dirs.get(0));
            if (json == null) out.error("404 Not Found", "No such folder");
            else out.bytes("application/json", json.getBytes("UTF-8"));
        } else if (path.startsWith("/thumb/")) {
            image(path.substring(7), false, out);
        } else if (path.startsWith("/preview/")) {
            image(path.substring(9), true, out);
        } else if (path.startsWith("/file/")) {
            original(path.substring(6), "application/octet-stream", headers, out);
        } else if (path.startsWith("/photo/")) {
            original(path.substring(7), "image/x-sony-arw", headers, out);
        } else if (path.startsWith("/focus/")) {
            File file = catalog.resolve(path.substring(7));
            if (file == null) out.error("404 Not Found", "No such photo");
            else out.bytes("application/json", PhotoInfo.read(file).focusJson().getBytes("UTF-8"));
        } else if (path.startsWith("/raw/")) {
            File file = catalog.resolve(path.substring(5));
            String json = file == null ? null : PhotoInfo.read(file).rawJson();
            if (json == null) out.error("404 Not Found", "No supported RAW data");
            else out.bytes("application/json", json.getBytes("UTF-8"));
        } else if (path.equals("/zip")) {
            zip(parameters(query, "f"), out);
        } else {
            out.error("404 Not Found", "Not found");
        }
    }

    private void image(String path, boolean large, Response out) throws IOException {
        File file = catalog.resolve(path);
        if (file == null) {
            out.error("404 Not Found", "No such photo");
            return;
        }
        out.header("Content-Type", "image/jpeg");
        out.header("Cache-Control", "max-age=3600");
        if (large && isJpg(file)) {
            out.header("Content-Length", Long.toString(file.length()));
            if (out.begin("200 OK")) out.copy(file, 0, file.length());
            return;
        }
        PhotoInfo info = PhotoInfo.read(file);
        PhotoInfo.Jpeg jpeg = large ? info.preview : info.thumbnail;
        if (jpeg == null) {
            out.reset();
            out.error("404 Not Found", "No embedded image");
            return;
        }
        byte[] rotation = info.orientation == 1 ? new byte[0] : PhotoInfo.orientationSegment(info.orientation);
        out.header("Content-Length", Integer.toString(jpeg.length + rotation.length));
        if (out.begin("200 OK")) {
            // The rotation goes right after the JPEG's two-byte start marker.
            out.stream.write(new byte[] {(byte) 0xFF, (byte) 0xD8});
            out.stream.write(rotation);
            out.copy(file, jpeg.offset + 2, jpeg.length - 2);
        }
    }

    private void original(String path, String rawType, Map<String, String> headers, Response out) throws IOException {
        File file = catalog.resolve(path);
        if (file == null) {
            out.error("404 Not Found", "No such photo");
            return;
        }
        long size = file.length();
        String etag = "\"" + Long.toHexString(size) + "-" + Long.toHexString(file.lastModified()) + "\"";
        String range = headers.get("range");
        String ifRange = headers.get("if-range");
        long[] span = range == null || (ifRange != null && !ifRange.equals(etag)) ? null : parseRange(range, size);

        out.header("Accept-Ranges", "bytes");
        out.header("ETag", etag);
        if (span != null && span[0] > span[1]) {
            out.header("Content-Range", "bytes */" + size);
            out.error("416 Requested Range Not Satisfiable", "Bad range");
            return;
        }
        // For browser downloads the generic type stops them from opening or converting an ARW.
        out.header("Content-Type", isJpg(file) ? "image/jpeg" : rawType);
        out.header("Content-Disposition", "attachment; filename=\"" + file.getName() + "\"");
        if (span != null) out.header("Content-Range", "bytes " + span[0] + "-" + span[1] + "/" + size);
        long offset = span == null ? 0 : span[0];
        long length = span == null ? size : span[1] - span[0] + 1;
        out.header("Content-Length", Long.toString(length));
        if (out.begin(span == null ? "200 OK" : "206 Partial Content")) out.copy(file, offset, length);
    }

    private void zip(List<String> paths, Response out) throws IOException {
        Map<String, File> entries = new LinkedHashMap<String, File>();
        long total = 0;
        for (String path : new java.util.LinkedHashSet<String>(paths)) {
            File file = catalog.resolve(path);
            if (file == null) {
                out.error("404 Not Found", "No such photo: check the card");
                return;
            }
            String name = entries.containsKey(file.getName()) ? path.replace('/', '_') : file.getName();
            entries.put(name, file);
            total += file.length();
        }
        if (entries.isEmpty()) {
            out.error("400 Bad Request", "No photos selected");
            return;
        }
        if (total > MAX_ZIP) {
            out.error("413 Request Entity Too Large", "Selection is over 4 GB");
            return;
        }
        out.header("Content-Type", "application/zip");
        out.header("Content-Disposition", "attachment; filename=\"camera-" + entries.size() + "-photos.zip\"");
        // Chunked, so a dropped connection shows up as a failed download and not as a short zip.
        out.header("Transfer-Encoding", "chunked");
        if (!out.begin("200 OK")) return;

        ChunkedStream chunks = new ChunkedStream(out.stream);
        ZipOutputStream zip = new ZipOutputStream(chunks);
        zip.setLevel(0);
        byte[] buffer = new byte[BUFFER];
        for (Map.Entry<String, File> entry : entries.entrySet()) {
            ZipEntry header = new ZipEntry(entry.getKey());
            header.setTime(entry.getValue().lastModified());
            zip.putNextEntry(header);
            InputStream in = new FileInputStream(entry.getValue());
            try {
                int read;
                while ((read = in.read(buffer)) > 0) zip.write(buffer, 0, read);
            } finally {
                in.close();
            }
            zip.closeEntry();
        }
        zip.finish();
        chunks.finish();
    }

    /** Returns {first, last}; first > last if unsatisfiable; null to ignore the header. */
    static long[] parseRange(String range, long size) {
        if (!range.startsWith("bytes=") || range.indexOf(',') >= 0) return null;
        String spec = range.substring(6).trim();
        int dash = spec.indexOf('-');
        if (dash < 0) return null;
        try {
            String first = spec.substring(0, dash), last = spec.substring(dash + 1);
            if (first.length() == 0) {
                long suffix = Long.parseLong(last);
                return suffix <= 0 ? new long[] {1, 0} : new long[] {Math.max(0, size - suffix), size - 1};
            }
            long from = Long.parseLong(first);
            long to = last.length() == 0 ? size - 1 : Math.min(Long.parseLong(last), size - 1);
            if (last.length() > 0 && Long.parseLong(last) < from) return null;
            return from >= size ? new long[] {1, 0} : new long[] {from, to};
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static boolean isJpg(File file) {
        return file.getName().toUpperCase(Locale.US).endsWith(".JPG");
    }

    private static List<String> parameters(String query, String key) throws IOException {
        List<String> values = new ArrayList<String>();
        for (String pair : query.split("&")) {
            if (!pair.startsWith(key + "=")) continue;
            try {
                values.add(URLDecoder.decode(pair.substring(key.length() + 1), "UTF-8"));
            } catch (IllegalArgumentException e) {
                values.add(""); // malformed escape: matches no photo
            }
        }
        return values;
    }

    private static String readLine(InputStream in, int[] budget) throws IOException {
        StringBuilder line = new StringBuilder();
        int c;
        while ((c = in.read()) >= 0) {
            if (--budget[0] < 0) return null;
            if (c == '\n') return line.toString();
            if (c != '\r') line.append((char) c);
        }
        return null;
    }

    // Separate overloads: ServerSocket and Socket are not Closeable on old Android.
    private static void closeQuietly(ServerSocket socket) {
        try {
            socket.close();
        } catch (IOException e) {
            // nothing left to do
        }
    }

    private static void closeQuietly(Socket socket) {
        try {
            socket.close();
        } catch (IOException e) {
            // nothing left to do
        }
    }

    private static class Response {
        final OutputStream stream;
        boolean head;
        private final StringBuilder headers = new StringBuilder();

        Response(OutputStream stream) {
            this.stream = stream;
        }

        void header(String name, String value) {
            headers.append(name).append(": ").append(value).append("\r\n");
        }

        void reset() {
            headers.setLength(0);
        }

        /** Sends the headers. Returns false if the client doesn't want a body. */
        boolean begin(String status) throws IOException {
            String text = "HTTP/1.1 " + status + "\r\n" + headers
                + "X-Content-Type-Options: nosniff\r\nConnection: close\r\n\r\n";
            stream.write(text.getBytes("ISO-8859-1"));
            if (head) stream.flush();
            return !head;
        }

        void bytes(String type, byte[] body) throws IOException {
            header("Content-Type", type);
            header("Cache-Control", "no-store");
            header("Content-Length", Integer.toString(body.length));
            if (begin("200 OK")) {
                stream.write(body);
                stream.flush();
            }
        }

        void error(String status, String message) throws IOException {
            byte[] body = message.getBytes("UTF-8");
            header("Content-Type", "text/plain; charset=utf-8");
            header("Content-Length", Integer.toString(body.length));
            if (begin(status)) {
                stream.write(body);
                stream.flush();
            }
        }

        void copy(File file, long offset, long length) throws IOException {
            RandomAccessFile in = new RandomAccessFile(file, "r");
            try {
                in.seek(offset);
                byte[] buffer = new byte[BUFFER];
                while (length > 0) {
                    int read = in.read(buffer, 0, (int) Math.min(buffer.length, length));
                    if (read < 0) throw new IOException("File got shorter");
                    stream.write(buffer, 0, read);
                    length -= read;
                }
                stream.flush();
            } finally {
                in.close();
            }
        }
    }

    private static class ChunkedStream extends OutputStream {
        private final OutputStream out;
        private final byte[] buffer = new byte[BUFFER];
        private int used;

        ChunkedStream(OutputStream out) {
            this.out = out;
        }

        @Override
        public void write(int b) throws IOException {
            write(new byte[] {(byte) b}, 0, 1);
        }

        @Override
        public void write(byte[] data, int offset, int length) throws IOException {
            while (length > 0) {
                int n = Math.min(length, buffer.length - used);
                System.arraycopy(data, offset, buffer, used, n);
                used += n;
                offset += n;
                length -= n;
                if (used == buffer.length) flushChunk();
            }
        }

        private void flushChunk() throws IOException {
            if (used == 0) return;
            out.write((Integer.toHexString(used) + "\r\n").getBytes("ISO-8859-1"));
            out.write(buffer, 0, used);
            out.write("\r\n".getBytes("ISO-8859-1"));
            used = 0;
        }

        void finish() throws IOException {
            flushChunk();
            out.write("0\r\n\r\n".getBytes("ISO-8859-1"));
            out.flush();
        }
    }
}
