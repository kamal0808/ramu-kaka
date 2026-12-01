package social.topc.ramu.bridge;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URI;
import java.net.URLConnection;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Read-only file server behind the phone bridge: a bearer token, GET only, nothing outside root.
 * No Android classes, so a JVM test can run it. The caller binds the socket (to the Tailscale
 * address only).
 */
class BridgeServer {
    private static final int MAX_HEAD = 8192;
    private static final String[] PHOTO_EXT = {".jpg", ".jpeg", ".png", ".webp", ".heic", ".avif", ".dng"};

    private final File root;
    private final String camera; // relative to root
    private final byte[] bearer;
    private final ExecutorService pool = Executors.newFixedThreadPool(4);

    BridgeServer(File root, String camera, String token) {
        this.root = root;
        this.camera = camera;
        this.bearer = ("Bearer " + token).getBytes(StandardCharsets.UTF_8);
    }

    void serve(ServerSocket ss) {
        while (true) {
            Socket s;
            try {
                s = ss.accept();
            } catch (IOException e) { // closed: the switch was turned off
                pool.shutdownNow();
                return;
            }
            pool.execute(() -> handle(s));
        }
    }

    private void handle(Socket s) {
        try (Socket sock = s) {
            sock.setSoTimeout(15_000);
            String[] lines = readHead(sock.getInputStream()).split("\r\n");
            String[] req = lines[0].split(" ");
            OutputStream out = sock.getOutputStream();
            String auth = null;
            for (String h : lines) if (h.regionMatches(true, 0, "authorization:", 0, 14)) auth = h.substring(14).trim();
            if (auth == null || !MessageDigest.isEqual(bearer, auth.getBytes(StandardCharsets.UTF_8))) {
                text(out, 401, "unauthorized");
            } else if (req.length < 2 || !req[0].equals("GET")) {
                text(out, 405, "read-only");
            } else {
                route(out, URI.create(req[1]));
            }
        } catch (Exception e) { // bad request, timeout or a client that went away
        }
    }

    private void route(OutputStream out, URI uri) throws IOException {
        Map<String, String> q = query(uri.getRawQuery());
        switch (uri.getPath()) {
            case "/photos": {
                int n = Math.max(1, Math.min(50, parse(q.get("n"), 5)));
                File[] photos = photos();
                json(out, listing(Arrays.copyOf(photos, Math.min(n, photos.length))));
                return;
            }
            case "/photos/latest": {
                File[] photos = photos();
                if (photos.length == 0) text(out, 404, "no photos");
                else file(out, photos[0]);
                return;
            }
            case "/files": {
                File dir = resolve(q.getOrDefault("path", ""));
                File[] kids = dir == null ? null : dir.listFiles();
                if (kids == null) { text(out, 404, "not a folder"); return; }
                Arrays.sort(kids, Comparator.comparing(File::getName));
                json(out, listing(kids));
                return;
            }
            case "/file": {
                File f = resolve(q.getOrDefault("path", ""));
                if (f == null || !f.isFile()) text(out, 404, "not a file");
                else file(out, f);
                return;
            }
            default:
                text(out, 404, "not found");
        }
    }

    private File[] photos() {
        File[] all = new File(root, camera).listFiles(f -> {
            String n = f.getName().toLowerCase();
            if (!f.isFile() || n.startsWith(".")) return false; // camera's unfinished files start with a dot
            for (String e : PHOTO_EXT) if (n.endsWith(e)) return true;
            return false;
        });
        if (all == null) return new File[0];
        Arrays.sort(all, Comparator.comparingLong(File::lastModified).reversed());
        return all;
    }

    /** The file under root, or null when the path leads out of it. */
    File resolve(String rel) throws IOException {
        String base = root.getCanonicalPath();
        File f = new File(root, rel).getCanonicalFile();
        boolean inside = f.getPath().equals(base) || f.getPath().startsWith(base + File.separator);
        return inside ? f : null;
    }

    private String listing(File[] files) throws IOException {
        String base = root.getCanonicalPath();
        StringBuilder sb = new StringBuilder("[");
        for (File f : files) {
            if (sb.length() > 1) sb.append(',');
            String rel = f.getCanonicalPath().substring(base.length()).replaceFirst("^/", "");
            sb.append("{\"name\":").append(quote(f.getName())).append(",\"path\":").append(quote(rel))
                    .append(",\"dir\":").append(f.isDirectory()).append(",\"size\":").append(f.length())
                    .append(",\"modified\":").append(f.lastModified()).append('}');
        }
        return sb.append(']').toString();
    }

    private static String quote(String s) {
        StringBuilder sb = new StringBuilder("\"");
        for (char c : s.toCharArray()) {
            if (c == '"' || c == '\\') sb.append('\\').append(c);
            else if (c < 0x20) sb.append(String.format("\\u%04x", (int) c));
            else sb.append(c);
        }
        return sb.append('"').toString();
    }

    private static Map<String, String> query(String raw) throws IOException {
        Map<String, String> m = new HashMap<>();
        if (raw == null) return m;
        for (String kv : raw.split("&")) {
            String[] p = kv.split("=", 2);
            m.put(URLDecoder.decode(p[0], "UTF-8"), p.length > 1 ? URLDecoder.decode(p[1], "UTF-8") : "");
        }
        return m;
    }

    private static int parse(String s, int dflt) {
        try { return s == null ? dflt : Integer.parseInt(s); } catch (NumberFormatException e) { return dflt; }
    }

    private static String readHead(InputStream in) throws IOException {
        ByteArrayOutputStream head = new ByteArrayOutputStream();
        int b, tail = 0;
        while (head.size() < MAX_HEAD && (b = in.read()) != -1) {
            head.write(b);
            tail = (b == '\r' || b == '\n') ? tail + 1 : 0;
            if (tail == 4) break;
        }
        return head.toString("ISO-8859-1");
    }

    private static void json(OutputStream out, String body) throws IOException {
        send(out, 200, "application/json", body.getBytes(StandardCharsets.UTF_8));
    }

    private static void text(OutputStream out, int code, String body) throws IOException {
        send(out, code, "text/plain", body.getBytes(StandardCharsets.UTF_8));
    }

    private static void send(OutputStream out, int code, String type, byte[] body) throws IOException {
        head(out, code, type, body.length);
        out.write(body);
        out.flush();
    }

    // shortcut: no Range support, a dropped download restarts; add it when big videos matter
    private static void file(OutputStream out, File f) throws IOException {
        String type = URLConnection.guessContentTypeFromName(f.getName());
        head(out, 200, type == null ? "application/octet-stream" : type, f.length());
        try (InputStream in = new FileInputStream(f)) {
            byte[] buf = new byte[64 * 1024];
            for (int n; (n = in.read(buf)) > 0; ) out.write(buf, 0, n);
        }
        out.flush();
    }

    private static void head(OutputStream out, int code, String type, long length) throws IOException {
        String reason = code == 200 ? "OK" : code == 401 ? "Unauthorized" : code == 405 ? "Method Not Allowed" : "Not Found";
        out.write(("HTTP/1.1 " + code + " " + reason + "\r\nContent-Type: " + type + "\r\nContent-Length: " + length
                + "\r\nConnection: close\r\n\r\n").getBytes(StandardCharsets.ISO_8859_1));
    }
}
