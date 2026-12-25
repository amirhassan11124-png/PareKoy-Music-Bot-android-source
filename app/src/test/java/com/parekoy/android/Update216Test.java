package com.parekoy.android;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import com.parekoy.bot.AppUpdate;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.io.BufferedReader;
import java.io.File;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.HashMap;
import java.util.Map;

/**
 * 2.16.1: a download that answers 200 but brings nothing back must not be taken as a finished
 * download. This is the phone's failure reproduced on a local server: GitHub answers the release
 * link with a redirect to a signed address, and something in the phone's network answers that with
 * an empty 200. The old code wrote a 0-byte file and the size check then told the user that
 * version.json disagreed, which blamed the data instead of the download.
 */
public class Update216Test {

    private ServerSocket server;
    private Thread thread;
    private final Map<String, Object[]> routes = new HashMap<>();   // path -> {code, body, location}

    @Before
    public void up() throws Exception {
        server = new ServerSocket(0);
        thread = new Thread(() -> {
            while (!server.isClosed()) {
                try (Socket s = server.accept()) { serve(s); } catch (Exception ignored) { }
            }
        });
        thread.setDaemon(true);
        thread.start();
    }

    @After
    public void down() throws Exception { server.close(); }

    /** A path's answer: the status, the bytes (null for none) and an optional Location. */
    private void route(String path, int code, byte[] body, String location) {
        routes.put(path, new Object[]{code, body, location});
    }

    private void serve(Socket s) throws Exception {
        BufferedReader in = new BufferedReader(new InputStreamReader(s.getInputStream(), StandardCharsets.UTF_8));
        String line = in.readLine();
        if (line == null) return;
        String path = line.split(" ")[1];
        while (true) { String h = in.readLine(); if (h == null || h.isEmpty()) break; }
        Object[] r = routes.get(path);
        OutputStream o = s.getOutputStream();
        if (r == null) {
            o.write("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".getBytes(StandardCharsets.UTF_8));
            return;
        }
        int code = (Integer) r[0];
        byte[] body = (byte[]) r[1];
        String loc = (String) r[2];
        StringBuilder head = new StringBuilder("HTTP/1.1 " + code + " X\r\nConnection: close\r\n");
        if (loc != null) head.append("Location: http://127.0.0.1:").append(server.getLocalPort()).append(loc).append("\r\n");
        head.append("Content-Length: ").append(body == null ? 0 : body.length).append("\r\n\r\n");
        o.write(head.toString().getBytes(StandardCharsets.UTF_8));
        if (body != null) o.write(body);
        o.flush();
    }

    private static AppUpdate.Info info(String apkUrl, long size) {
        AppUpdate.Info i = new AppUpdate.Info();
        i.version = "2.16";
        i.apkUrl = apkUrl;
        i.size = size;
        return i;
    }

    private String url(String path) { return "http://127.0.0.1:" + server.getLocalPort() + path; }

    private File temp() throws Exception {
        return File.createTempFile("parekoy-dl", ".apk");
    }

    @Test
    public void anEmptyTwoHundredIsAFailedDownload_notAFinishedOne() throws Exception {
        // 302 to a signed address, and that address answers 200 with no bytes: the phone's case.
        route("/empty", 200, null, null);
        route("/rel", 302, null, "/empty");
        File out = temp();
        AppUpdate.Info i = info(url("/rel"), 116163600);
        try {
            AppUpdater.downloadTo(i, out, () -> false, (pct, mb) -> { });
            fail("downloadTo returned with a " + out.length() + "-byte file");
        } catch (Exception e) {
            System.out.println("EMPTY CASE: " + e.getClass().getSimpleName() + ": " + e.getMessage());
            assertTrue(e instanceof AppUpdater.EmptyDownload);
        }
        assertEquals(0, out.length());
    }

    @Test
    public void aShortDownloadIsAFailedDownload() throws Exception {
        route("/short", 200, new byte[1000], null);
        route("/rel2", 302, null, "/short");
        File out = temp();
        AppUpdate.Info i = info(url("/rel2"), 5000);
        try {
            AppUpdater.downloadTo(i, out, () -> false, (pct, mb) -> { });
            fail("downloadTo returned with a short file");
        } catch (Exception e) {
            System.out.println("SHORT CASE: " + e.getClass().getSimpleName() + ": " + e.getMessage());
            assertTrue(e instanceof AppUpdater.EmptyDownload);
        }
    }

    @Test
    public void aWholeDownloadStillWorks() throws Exception {
        byte[] body = new byte[4096];
        for (int k = 0; k < body.length; k++) body[k] = (byte) (k * 7);
        route("/file", 200, body, null);
        route("/rel3", 302, null, "/file");
        File out = temp();
        AppUpdate.Info i = info(url("/rel3"), body.length);
        AppUpdater.downloadTo(i, out, () -> false, (pct, mb) -> { });
        assertEquals(body.length, out.length());
        assertTrue(java.util.Arrays.equals(body, Files.readAllBytes(out.toPath())));
    }

    @Test
    public void whenTheRedirectRouteKeepsComingBackEmpty_theAssetRouteIsUsed() throws Exception {
        byte[] body = new byte[2048];
        for (int k = 0; k < body.length; k++) body[k] = (byte) k;
        route("/empty2", 200, null, null);
        route("/rel4", 302, null, "/empty2");
        route("/asset", 200, body, null);
        File out = temp();
        AppUpdate.Info i = info(url("/rel4"), body.length);
        i.assetApiUrl = url("/asset");
        AppUpdater.downloadTo(i, out, () -> false, (pct, mb) -> { });
        assertEquals(body.length, out.length());
        System.out.println("FALLBACK WORKED: " + out.length() + " bytes through the asset route");
    }
}
