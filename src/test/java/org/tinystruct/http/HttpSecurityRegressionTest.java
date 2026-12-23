package org.tinystruct.http;

import com.sun.net.httpserver.HttpContext;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpPrincipal;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.tinystruct.data.Attachment;
import org.tinystruct.data.FileEntity;
import org.tinystruct.transfer.http.upload.ContentDisposition;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class HttpSecurityRegressionTest {

    static final class MinimalExchange extends HttpExchange {
        private final com.sun.net.httpserver.Headers reqHeaders = new com.sun.net.httpserver.Headers();
        private final com.sun.net.httpserver.Headers respHeaders = new com.sun.net.httpserver.Headers();
        private final URI uri;
        private final String method;
        private final byte[] body;
        private int responseCode = -1;
        private final ByteArrayOutputStream respBody = new ByteArrayOutputStream();

        MinimalExchange(String method, String rawUri, byte[] body) {
            this.method = method;
            this.uri = URI.create(rawUri);
            this.body = body != null ? body : new byte[0];
        }

        @Override public com.sun.net.httpserver.Headers getRequestHeaders() { return reqHeaders; }
        @Override public com.sun.net.httpserver.Headers getResponseHeaders() { return respHeaders; }
        @Override public URI getRequestURI() { return uri; }
        @Override public String getRequestMethod() { return method; }
        @Override public HttpContext getHttpContext() { return null; }
        @Override public void close() { }
        @Override public InputStream getRequestBody() { return new ByteArrayInputStream(body); }
        @Override public OutputStream getResponseBody() { return respBody; }
        @Override public void sendResponseHeaders(int rCode, long responseLength) { this.responseCode = rCode; }
        @Override public InetSocketAddress getRemoteAddress() { return null; }
        @Override public int getResponseCode() { return responseCode; }
        @Override public InetSocketAddress getLocalAddress() { return null; }
        @Override public String getProtocol() { return "HTTP/1.1"; }
        @Override public Object getAttribute(String name) { return null; }
        @Override public void setAttribute(String name, Object value) { }
        @Override public void setStreams(InputStream i, OutputStream o) { }
        @Override public HttpPrincipal getPrincipal() { return null; }
    }

    @Test
    void unknownHeaderNamesDoNotGrowGlobalHeaderMap() throws Exception {
        // Ensure Header.<clinit> has executed
        assertNotNull(Header.ACCEPT);
        int baseline = Header.registeredHeaderCount();
        assertTrue(baseline > 0);

        int threads = 8;
        int perThread = 500;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch latch = new CountDownLatch(threads);
        AtomicReference<Throwable> failure = new AtomicReference<>();

        for (int t = 0; t < threads; t++) {
            final int tid = t;
            pool.submit(() -> {
                try {
                    for (int i = 0; i < perThread; i++) {
                        Header custom = Header.value0f("X-Untrusted-" + tid + "-" + i);
                        assertEquals("X-Untrusted-" + tid + "-" + i, custom.name());
                        Header direct = new Header("X-Direct-" + tid + "-" + i);
                        assertEquals("X-Direct-" + tid + "-" + i, direct.name());
                        assertSame(Header.AUTHORIZATION, Header.value0f("authorization"));
                    }
                } catch (Throwable err) {
                    failure.compareAndSet(null, err);
                } finally {
                    latch.countDown();
                }
            });
        }

        assertTrue(latch.await(15, TimeUnit.SECONDS));
        pool.shutdown();
        assertNull(failure.get());
        assertEquals(baseline, Header.registeredHeaderCount(),
                "Untrusted header names must not be cached in Header's global map");

        // Custom headers normalized to HttpExchange's "First-upper-rest-lower" form must remain
        // findable via case-insensitive Headers.contains() as well as Headers.get().
        MinimalExchange customEx = new MinimalExchange("GET", "/", null);
        customEx.getRequestHeaders().set("Mcp-Session-Id", "sess-abc");
        ServerRequest customReq = new ServerRequest(customEx);
        assertTrue(customReq.headers().contains(Header.value0f("Mcp-Session-Id")),
                "Headers.contains() must match non-standard header names case-insensitively");
        assertTrue(customReq.headers().contains(Header.value0f("mcp-session-id")));
    }

    @Test
    void multipartSanitizesTraversalFilenamesAndHandlesEmptyQuotes() throws Exception {
        assertEquals("pwn", MultipartData.sanitizeFilename("../../etc/cron.d/pwn"));
        assertEquals("win.ini", MultipartData.sanitizeFilename("..\\..\\Windows\\win.ini"));
        assertEquals("report.pdf", MultipartData.sanitizeFilename("C:\\Users\\alice\\report.pdf"));
        assertNull(MultipartData.sanitizeFilename(".."));
        assertNull(MultipartData.sanitizeFilename("."));
        assertNull(MultipartData.sanitizeFilename(""));
        assertNull(MultipartData.sanitizeFilename("../"));

        String boundary = "----TinyBoundary123";
        String multipartBody = "--" + boundary + "\r\n"
                + "Content-Disposition: form-data; name=\"a\"; filename=\"\"\r\n"
                + "Content-Type: application/octet-stream\r\n\r\n"
                + "\r\n"
                + "--" + boundary + "\r\n"
                + "Content-Disposition: form-data; filename=\"../../etc/passwd\"; name=\"uploadField\"\r\n"
                + "Content-Type: text/plain\r\n\r\n"
                + "safe-body\r\n"
                + "--" + boundary + "--\r\n";

        MinimalExchange ex = new MinimalExchange("POST", "/upload", multipartBody.getBytes(StandardCharsets.ISO_8859_1));
        ex.getRequestHeaders().set("Content-Type", "multipart/form-data; boundary=" + boundary);
        ServerRequest req = new ServerRequest(ex);

        // Verify 'name' attribute is not misparsed from the tail of 'filename' when filename precedes name
        MultipartData directParser = new MultipartData(new ServerRequest(
                createMultipartExchange(boundary,
                        "--" + boundary + "\r\n"
                        + "Content-Disposition: form-data; filename=\"doc.pdf\"; name=\"uploadField\"\r\n"
                        + "Content-Type: application/pdf\r\n\r\n"
                        + "PDF\r\n"
                        + "--" + boundary + "--\r\n")));
        ContentDisposition firstPart = directParser.getNextPart();
        assertNotNull(firstPart);
        assertEquals("uploadField", firstPart.getName(),
                "parseForAttribute('name') must not match inside 'filename=\"...\"'");
        assertEquals("doc.pdf", firstPart.getFileName());

        List<FileEntity> attachments = req.getAttachments();
        assertNotNull(attachments);
        assertEquals(1, attachments.size(), "Empty filename=\"\" part must not produce a file attachment");
        assertEquals("passwd", attachments.get(0).getFilename());
        assertEquals("safe-body", new String(attachments.get(0).get(), StandardCharsets.UTF_8));
    }

    private static MinimalExchange createMultipartExchange(String boundary, String rawBody) {
        MinimalExchange ex = new MinimalExchange("POST", "/upload", rawBody.getBytes(StandardCharsets.ISO_8859_1));
        ex.getRequestHeaders().set("Content-Type", "multipart/form-data; boundary=" + boundary);
        return ex;
    }

    @Test
    void attachmentGetFileAndSaveToPreventPathTraversal(@TempDir Path tempDir) throws Exception {
        Attachment attachment = new Attachment();
        attachment.setFilename("../../escaped-target.txt");
        attachment.setContent("payload".getBytes(StandardCharsets.UTF_8));

        File tempFile = attachment.getFile();
        try {
            assertTrue(tempFile.exists());
            Path cwd = Path.of("").toAbsolutePath().normalize();
            assertFalse(tempFile.toPath().toAbsolutePath().normalize().equals(cwd.resolve("../../escaped-target.txt").normalize()),
                    "getFile() must write to a temporary file rather than resolving client filename directly");
            assertEquals("payload", Files.readString(tempFile.toPath(), StandardCharsets.UTF_8));
        } finally {
            tempFile.delete();
        }

        Path saved = attachment.saveTo(tempDir);
        assertEquals(tempDir.toAbsolutePath().normalize().resolve("escaped-target.txt"), saved);
        assertEquals("payload", Files.readString(saved, StandardCharsets.UTF_8));

        Attachment dotDot = new Attachment();
        dotDot.setFilename("..");
        dotDot.setContent("bad".getBytes(StandardCharsets.UTF_8));
        assertThrows(IOException.class, () -> dotDot.saveTo(tempDir));
    }

    @Test
    void reforwardBlocksOpenRedirectsAndKeepsRequestCookies() throws Exception {
        // External 'from' parameter must fall back to '/'
        for (String malicious : new String[]{
                "https://evil.example/phish",
                "//evil.example/phish",
                "https%3A%2F%2Fevil.example%2Fphish",
                "%2f%2fevil.example",
                "/\\evil.example",
                "/ok\r\nSet-Cookie: injected=1"
        }) {
            String encoded = java.net.URLEncoder.encode(malicious, StandardCharsets.UTF_8);
            MinimalExchange ex = new MinimalExchange("GET", "/?q=error&from=" + encoded, null);
            ex.getRequestHeaders().set("Host", "app.example.com");
            ex.getRequestHeaders().add("Cookie", "JSESSIONID=0123456789ABCDEF0123456789ABCDEF");
            ServerRequest req = new ServerRequest(ex);
            ServerResponse resp = new ServerResponse(ex);

            Reforward rf = new Reforward(req, resp);
            rf.forward();

            assertEquals("/", ex.getResponseHeaders().getFirst("Location"),
                    "Malicious redirect target must fall back to '/': " + malicious);
            // Reforward re-sends the request cookies so they survive the redirect (existing
            // behavior applications rely on), but nothing from the 'from' value may become a header.
            java.util.List<String> setCookies = ex.getResponseHeaders().get("Set-Cookie");
            assertNotNull(setCookies, "Reforward must re-send the request cookies via Set-Cookie");
            assertTrue(setCookies.stream().anyMatch(c -> c.contains("JSESSIONID")),
                    "The request's JSESSIONID must be re-sent: " + setCookies);
            // Re-sending must keep the cookie, not expire it: Max-Age=0 made the browser drop the
            // session cookie on every Reforward, so the user had to log in again.
            assertTrue(setCookies.stream().noneMatch(c -> c.contains("Max-Age=0")),
                    "A re-sent request cookie must not be expired: " + setCookies);
            assertTrue(setCookies.stream().noneMatch(c -> c.contains("injected")),
                    "A CR/LF in 'from' must not inject a cookie: " + setCookies);
        }

        // Valid same-origin relative path is preserved
        MinimalExchange okEx = new MinimalExchange("GET", "/?q=error&from=%2Fdashboard%3Ftab%3D2", null);
        okEx.getRequestHeaders().set("Host", "app.example.com");
        Reforward okRf = new Reforward(new ServerRequest(okEx), new ServerResponse(okEx));
        okRf.forward();
        assertEquals("/dashboard?tab=2", okEx.getResponseHeaders().getFirst("Location"));

        // External HTTPS Referer must be rejected (verifying operator-precedence fix)
        MinimalExchange badRefEx = new MinimalExchange("GET", "/?q=error", null);
        badRefEx.getRequestHeaders().set("Host", "app.example.com");
        badRefEx.getRequestHeaders().set("Referer", "https://evil.example/landing");
        Reforward badRefRf = new Reforward(new ServerRequest(badRefEx), new ServerResponse(badRefEx));
        badRefRf.forward();
        assertEquals("/", badRefEx.getResponseHeaders().getFirst("Location"));

        // Same-host Referer is normalized to its relative path
        MinimalExchange goodRefEx = new MinimalExchange("GET", "/?q=error", null);
        goodRefEx.getRequestHeaders().set("Host", "app.example.com");
        goodRefEx.getRequestHeaders().set("Referer", "https://app.example.com/orders?page=3");
        Reforward goodRefRf = new Reforward(new ServerRequest(goodRefEx), new ServerResponse(goodRefEx));
        goodRefRf.forward();
        assertEquals("/orders?page=3", goodRefEx.getResponseHeaders().getFirst("Location"));
    }

    @Test
    void memorySessionRepositoryEnforcesCapacityWithLruEviction() {
        MemorySessionRepository repo = new MemorySessionRepository(null, 20);
        assertEquals(20, repo.maxSessions());

        for (int i = 0; i < 20; i++) {
            repo.create("sess-" + i);
        }
        assertEquals(20, repo.size());

        // Touch sess-0 and sess-1 so they become recently used; sess-2 and sess-3 remain oldest
        assertNotNull(repo.findById("sess-0"));
        assertNotNull(repo.findById("sess-1"));

        // Exceed capacity -> triggers eviction down to 90% (18), evicting sess-2, sess-3, sess-4
        repo.create("sess-20");
        assertTrue(repo.size() <= 20, "Session count must stay bounded by maxSessions");
        assertNotNull(repo.findById("sess-0"), "Recently accessed session must survive LRU eviction");
        assertNotNull(repo.findById("sess-1"), "Recently accessed session must survive LRU eviction");
        assertNull(repo.findById("sess-2"), "Least recently used session should have been evicted");
    }

    @Test
    void ssePushManagerEnforcesMaxClientsCap() {
        SSEPushManager manager = new SSEPushManager() { };
        try {
            manager.setMaxClients(2);
            assertEquals(2, manager.getMaxClients());

            ServerResponse r1 = new ServerResponse(new MinimalExchange("GET", "/", null));
            ServerResponse r2 = new ServerResponse(new MinimalExchange("GET", "/", null));
            ServerResponse r3 = new ServerResponse(new MinimalExchange("GET", "/", null));

            assertTrue(manager.canRegister("sse-cap-1"));
            assertNotNull(manager.register("sse-cap-1", r1));
            assertNotNull(manager.register("sse-cap-2", r2));
            // Servers ask before sending the SSE headers, so a full manager can answer 503.
            assertFalse(manager.canRegister("sse-cap-3"));
            assertTrue(manager.canRegister("sse-cap-1"), "An already registered session is not refused");
            assertNull(manager.register("sse-cap-3", r3),
                    "SSEPushManager must reject new clients once maxClients capacity is reached");
        } finally {
            manager.shutdown();
        }
    }
}
