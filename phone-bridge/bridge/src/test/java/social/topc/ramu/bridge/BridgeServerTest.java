package social.topc.ramu.bridge;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

public class BridgeServerTest {
    private ServerSocket ss;
    private int port;

    @Before
    public void start() throws Exception {
        File base = Files.createTempDirectory("bridge").toFile();
        File root = new File(base, "storage");
        File cam = new File(root, "DCIM/Camera");
        cam.mkdirs();
        write(new File(cam, "old.jpg"), "old", 1_000);
        write(new File(cam, "new.jpg"), "new", 2_000);
        write(new File(cam, ".pending-1.jpg"), "half", 3_000);
        write(new File(cam, "notes.txt"), "text", 4_000);
        write(new File(base, "secret.txt"), "secret", 5_000);
        ss = new ServerSocket(0, 5, InetAddress.getLoopbackAddress());
        port = ss.getLocalPort();
        BridgeServer server = new BridgeServer(root, "DCIM/Camera", "tok");
        new Thread(() -> server.serve(ss)).start();
    }

    @After
    public void stop() throws Exception { ss.close(); }

    private static void write(File f, String body, long modified) throws Exception {
        Files.write(f.toPath(), body.getBytes(StandardCharsets.UTF_8));
        f.setLastModified(modified);
    }

    private HttpURLConnection get(String path, String auth, String method) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL("http://127.0.0.1:" + port + path).openConnection();
        c.setRequestMethod(method);
        if (auth != null) c.setRequestProperty("Authorization", auth);
        return c;
    }

    private String body(HttpURLConnection c) throws Exception {
        try (InputStream in = c.getInputStream()) { return new String(in.readAllBytes(), StandardCharsets.UTF_8); }
    }

    @Test
    public void needsTheToken() throws Exception {
        assertEquals(401, get("/photos/latest", null, "GET").getResponseCode());
        assertEquals(401, get("/photos/latest", "Bearer wrong", "GET").getResponseCode());
    }

    @Test
    public void readOnly() throws Exception {
        assertEquals(405, get("/photos", "Bearer tok", "POST").getResponseCode());
    }

    @Test
    public void newestPhotoSkipsUnfinishedAndNonPhotos() throws Exception {
        assertEquals("new", body(get("/photos/latest", "Bearer tok", "GET")));
        String list = body(get("/photos?n=5", "Bearer tok", "GET"));
        assertTrue(list.indexOf("new.jpg") < list.indexOf("old.jpg"));
        assertFalse(list.contains("pending") || list.contains("notes.txt"));
        assertFalse(body(get("/photos?n=1", "Bearer tok", "GET")).contains("old.jpg"));
    }

    @Test
    public void staysInsideRoot() throws Exception {
        assertEquals("old", body(get("/file?path=DCIM/Camera/old.jpg", "Bearer tok", "GET")));
        assertEquals(404, get("/file?path=../secret.txt", "Bearer tok", "GET").getResponseCode());
        assertEquals(404, get("/file?path=DCIM/Camera/../../../secret.txt", "Bearer tok", "GET").getResponseCode());
        assertEquals(404, get("/files?path=..", "Bearer tok", "GET").getResponseCode());
        assertTrue(body(get("/files?path=DCIM", "Bearer tok", "GET")).contains("\"Camera\""));
    }
}
