import com.rawexporter.core.Catalog;
import com.rawexporter.core.PhotoServer;

import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;
import java.util.concurrent.CompletableFuture;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import javax.imageio.ImageIO;

/** Desktop test of the server against a made-up card. "--serve DIR" keeps it running on port 8080. */
public class ServerTest {
    static final HttpClient http = HttpClient.newHttpClient();
    static int checks, failures;
    static String base;

    static void check(String name, boolean ok) {
        checks++;
        if (!ok) failures++;
        System.out.println((ok ? "ok    " : "FAIL  ") + name);
    }

    static byte[] jpeg(int w, int h, int n) throws Exception {
        BufferedImage image = new BufferedImage(w, h, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = image.createGraphics();
        g.setColor(Color.getHSBColor(n * 0.13f, 0.6f, 0.6f));
        g.fillRect(0, 0, w, h);
        g.setColor(Color.WHITE);
        g.fillOval(w / 4, h / 4, w / 3, h / 3);
        g.dispose();
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ImageIO.write(image, "jpg", out);
        return out.toByteArray();
    }

    /** TIFF laid out like an ARW: IFD0 -> preview, IFD1 -> thumbnail, then "sensor data". */
    static byte[] tiff(byte[] preview, byte[] thumb, byte[] tail, ByteOrder order) {
        int ifdSize = 2 + 24 + 4, data = 8 + 2 * ifdSize;
        ByteBuffer b = ByteBuffer.allocate(data + preview.length + thumb.length + tail.length).order(order);
        b.put(order == ByteOrder.LITTLE_ENDIAN ? new byte[] {'I', 'I'} : new byte[] {'M', 'M'});
        b.putShort((short) 42).putInt(8);
        int[][] images = {{data, preview.length, 8 + ifdSize}, {data + preview.length, thumb.length, 0}};
        for (int[] i : images) {
            b.putShort((short) 2);
            b.putShort((short) 0x201).putShort((short) 4).putInt(1).putInt(i[0]);
            b.putShort((short) 0x202).putShort((short) 4).putInt(1).putInt(i[1]);
            b.putInt(i[2]);
        }
        return b.put(preview).put(thumb).put(tail).array();
    }

    /** Only a thumbnail, and orientation 6 (camera held upright). */
    static byte[] tiffWithRotation(byte[] thumb) {
        ByteBuffer b = ByteBuffer.allocate(8 + 2 + 36 + 4 + thumb.length).order(ByteOrder.LITTLE_ENDIAN);
        b.put(new byte[] {'I', 'I'}).putShort((short) 42).putInt(8).putShort((short) 3);
        b.putShort((short) 0x112).putShort((short) 3).putInt(1).putInt(6);
        b.putShort((short) 0x201).putShort((short) 4).putInt(1).putInt(50);
        b.putShort((short) 0x202).putShort((short) 4).putInt(1).putInt(thumb.length);
        return b.putInt(0).put(thumb).array();
    }

    static byte[] exifJpeg(byte[] main, byte[] thumb) throws Exception {
        byte[] tiff = tiff(new byte[0], thumb, new byte[0], ByteOrder.BIG_ENDIAN);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(main, 0, 2);
        out.write(new byte[] {(byte) 0xFF, (byte) 0xE1, (byte) ((tiff.length + 8) >> 8), (byte) (tiff.length + 8)});
        out.write(new byte[] {'E', 'x', 'i', 'f', 0, 0});
        out.write(tiff);
        out.write(main, 2, main.length - 2);
        return out.toByteArray();
    }

    static HttpResponse<byte[]> get(String path, String... headers) throws Exception {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(base + path));
        if (headers.length > 0) request.headers(headers);
        return http.send(request.build(), HttpResponse.BodyHandlers.ofByteArray());
    }

    static String raw(String request) throws Exception {
        try (Socket s = new Socket("127.0.0.1", URI.create(base).getPort())) {
            s.getOutputStream().write(request.getBytes("ISO-8859-1"));
            return new String(s.getInputStream().readAllBytes(), "ISO-8859-1");
        }
    }

    public static void main(String[] args) throws Exception {
        boolean serve = args.length > 1 && args[0].equals("--serve");
        Path card = serve ? Path.of(args[1]) : Files.createTempDirectory("card");
        Path dir = Files.createDirectories(card.resolve("DCIM/100MSDCF"));
        Path newer = Files.createDirectories(card.resolve("DCIM/101MSDCF"));
        Files.writeString(card.resolve("secret.txt"), "secret");
        Files.writeString(dir.resolve("NOTES.TXT"), "secret");
        byte[] preview = jpeg(1616, 1080, 1), thumb = jpeg(160, 120, 1);
        byte[] sensor = new byte[25_000_000];
        new Random(1).nextBytes(sensor);
        byte[] arw = tiff(preview, thumb, sensor, ByteOrder.LITTLE_ENDIAN);
        byte[] jpg = exifJpeg(jpeg(1200, 800, 2), jpeg(160, 120, 2));
        Files.write(dir.resolve("DSC00001.ARW"), arw);
        Files.write(dir.resolve("DSC00001.JPG"), jpg);
        Files.write(dir.resolve("DSC00002.ARW"), new byte[] {'I', 'I', 42, 0, 9, 9}); // damaged
        Files.write(newer.resolve("DSC00001.ARW"), Arrays.copyOf(arw, 3_000_000));
        Files.write(dir.resolve("DSC00003.ARW"), tiffWithRotation(thumb));
        for (int i = 2; i < 80; i++) {
            Files.write(newer.resolve(String.format("DSC%05d.ARW", i)),
                tiff(jpeg(1616, 1080, i), jpeg(160, 120, i), new byte[1000], ByteOrder.LITTLE_ENDIAN));
        }

        PhotoServer server = new PhotoServer(new Catalog(new File(card.toFile(), "DCIM")),
            Files.readAllBytes(Path.of("assets/index.html")));
        server.start(serve ? 8080 : 0);
        base = "http://127.0.0.1:" + server.getPort();
        if (serve) {
            if (args.length > 2) server.setPicked(Arrays.asList(args).subList(2, args.length));
            System.out.println("Serving " + card + " at " + base);
            Thread.sleep(Long.MAX_VALUE);
        }

        check("page", new String(get("/").body(), "UTF-8").contains("<title>Camera photos"));
        check("folders newest first", new String(get("/api/folders").body()).equals("[\"101MSDCF\",\"100MSDCF\"]"));
        String list = new String(get("/api/files?dir=100MSDCF").body());
        check("list has photos and sizes", list.contains("DSC00001.ARW\",\"size\":" + arw.length) && list.contains(".JPG"));
        check("list hides other files", !list.contains("NOTES"));

        Catalog catalog = new Catalog(new File(card.toFile(), "DCIM"));
        List<String> shots = catalog.shots();
        check("shots: newest first, RAW hides its JPG", shots.get(0).equals("101MSDCF/DSC00079.ARW")
            && shots.contains("100MSDCF/DSC00001.ARW") && !shots.contains("100MSDCF/DSC00001.JPG") && shots.size() == 82);
        check("nothing picked", new String(get("/api/picked").body()).equals("[]"));
        server.setPicked(List.of("101MSDCF/DSC00005.ARW", "../secret.txt", "100MSDCF/DSC00001.ARW"));
        String picks = new String(get("/api/picked").body());
        check("picked photos in order, bad paths dropped", !picks.contains("secret")
            && picks.indexOf("101MSDCF/DSC00005.ARW") > 0 && picks.indexOf("100MSDCF/DSC00001.ARW") > picks.indexOf("DSC00005"));

        HttpResponse<byte[]> full = get("/file/100MSDCF/DSC00001.ARW");
        check("RAW is byte-identical", Arrays.equals(full.body(), arw));
        check("RAW downloads as .ARW", full.headers().firstValue("content-disposition").get().contains("DSC00001.ARW")
            && full.headers().firstValue("content-type").get().equals("application/octet-stream"));
        String etag = full.headers().firstValue("etag").get();
        HttpResponse<byte[]> part = get("/file/100MSDCF/DSC00001.ARW", "Range", "bytes=20000000-", "If-Range", etag);
        check("resume", part.statusCode() == 206
            && Arrays.equals(part.body(), Arrays.copyOfRange(arw, 20_000_000, arw.length)));
        part = get("/file/100MSDCF/DSC00001.ARW", "Range", "bytes=5-9");
        check("closed range", Arrays.equals(part.body(), Arrays.copyOfRange(arw, 5, 10)));
        part = get("/file/100MSDCF/DSC00001.ARW", "Range", "bytes=-10");
        check("suffix range", Arrays.equals(part.body(), Arrays.copyOfRange(arw, arw.length - 10, arw.length)));
        check("range past end is 416", get("/file/100MSDCF/DSC00001.ARW", "Range", "bytes=99999999-").statusCode() == 416);
        check("changed file restarts", get("/file/100MSDCF/DSC00001.ARW", "Range", "bytes=5-", "If-Range", "\"old\"").statusCode() == 200);

        check("ARW thumbnail", Arrays.equals(get("/thumb/100MSDCF/DSC00001.ARW").body(), thumb));
        check("ARW preview", Arrays.equals(get("/preview/100MSDCF/DSC00001.ARW").body(), preview));
        check("JPG thumbnail", Arrays.equals(get("/thumb/100MSDCF/DSC00001.JPG").body(), jpeg(160, 120, 2)));
        check("JPG preview is the photo", Arrays.equals(get("/preview/100MSDCF/DSC00001.JPG").body(), jpg));
        byte[] rotated = get("/thumb/100MSDCF/DSC00003.ARW").body();
        check("portrait thumbnail carries its rotation", rotated.length == thumb.length + 36 && rotated[31] == 6
            && ImageIO.read(new ByteArrayInputStream(rotated)).getWidth() == 160);
        check("no RAW description for a file without sensor data", get("/raw/100MSDCF/DSC00001.ARW").statusCode() == 404);
        HttpResponse<byte[]> photo = get("/photo/100MSDCF/DSC00001.ARW");
        check("photo route is typed as an image, same bytes", Arrays.equals(photo.body(), arw)
            && photo.headers().firstValue("content-type").get().equals("image/x-sony-arw"));
        check("no focus point", new String(get("/focus/100MSDCF/DSC00001.ARW").body()).equals("null")
            && get("/focus/100MSDCF/DSC99999.ARW").statusCode() == 404);
        check("damaged ARW has no thumbnail", get("/thumb/100MSDCF/DSC00002.ARW").statusCode() == 404);

        HttpResponse<byte[]> zip = get("/zip?f=100MSDCF/DSC00001.ARW&f=100MSDCF/DSC00001.JPG&f=101MSDCF/DSC00001.ARW");
        Path zipFile = Files.createTempFile("photos", ".zip");
        Files.write(zipFile, zip.body());
        try (ZipFile z = new ZipFile(zipFile.toFile())) {
            List<String> names = new ArrayList<>();
            for (ZipEntry e : java.util.Collections.list(z.entries())) names.add(e.getName());
            check("zip names", names.equals(List.of("DSC00001.ARW", "DSC00001.JPG", "101MSDCF_DSC00001.ARW")));
            check("zip contents", Arrays.equals(z.getInputStream(z.getEntry("DSC00001.ARW")).readAllBytes(), arw)
                && Arrays.equals(z.getInputStream(z.getEntry("DSC00001.JPG")).readAllBytes(), jpg));
        }
        Files.delete(zipFile);
        check("zip of nothing", get("/zip").statusCode() == 400);
        check("zip of missing file", get("/zip?f=100MSDCF/DSC99999.ARW").statusCode() == 404);

        for (String bad : new String[] {"/file/../secret.txt", "/file/100MSDCF/../../secret.txt", "/file/100MSDCF/NOTES.TXT",
                "/file/%2e%2e/secret.txt", "/file/100MSDCF/", "/file//DSC00001.ARW", "/zip?f=../secret.txt",
                "/zip?f=100MSDCF%2F..%2F..%2Fsecret.txt", "/api/files?dir=..", "/zip?f=%zz"}) {
            String answer = raw("GET " + bad + " HTTP/1.1\r\nHost: x\r\n\r\n");
            check("refused " + bad, answer.startsWith("HTTP/1.1 404") && !answer.contains("secret"));
        }
        check("POST refused", raw("POST / HTTP/1.1\r\n\r\n").startsWith("HTTP/1.1 405"));
        check("DELETE refused", raw("DELETE /file/100MSDCF/DSC00001.ARW HTTP/1.1\r\n\r\n").startsWith("HTTP/1.1 405")
            && Files.exists(dir.resolve("DSC00001.ARW")));
        String head = raw("HEAD /file/100MSDCF/DSC00001.ARW HTTP/1.1\r\n\r\n");
        check("HEAD has size, no body", head.contains("Content-Length: " + arw.length) && head.endsWith("\r\n\r\n"));
        check("garbage request", raw("hello\r\n\r\n").startsWith("HTTP/1.1 400"));

        for (int i = 0; i < 20; i++) { // cancelled downloads must not use up the workers
            Socket s = new Socket("127.0.0.1", server.getPort());
            s.getOutputStream().write("GET /file/100MSDCF/DSC00001.ARW HTTP/1.1\r\n\r\n".getBytes());
            s.getInputStream().read();
            s.close();
        }
        List<CompletableFuture<Boolean>> parallel = new ArrayList<>();
        for (int i = 0; i < 30; i++) {
            boolean big = i % 10 == 0;
            HttpRequest r = HttpRequest.newBuilder(URI.create(base + (big ? "/file/" : "/thumb/") + "100MSDCF/DSC00001.ARW")).build();
            parallel.add(http.sendAsync(r, HttpResponse.BodyHandlers.ofByteArray())
                .thenApply(x -> Arrays.equals(x.body(), big ? arw : thumb)));
        }
        boolean allOk = true;
        for (CompletableFuture<Boolean> f : parallel) allOk &= f.get();
        check("30 requests at once, after 20 cancelled", allOk);

        int port = server.getPort();
        server.stop();
        server.start(port);
        check("restarts on the same port", get("/api/folders").statusCode() == 200);
        server.stop();

        try (var tree = Files.walk(card)) {
            for (Path p : tree.sorted(java.util.Comparator.reverseOrder()).toList()) Files.delete(p);
        }
        System.out.println(checks - failures + "/" + checks + " passed");
        System.exit(failures == 0 ? 0 : 1);
    }
}
