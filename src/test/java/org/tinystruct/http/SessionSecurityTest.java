package org.tinystruct.http;

import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpContext;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpPrincipal;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class SessionSecurityTest {

    /** Minimal exchange: only what ServerRequest reads. */
    static final class FakeExchange extends HttpExchange {
        private final Headers requestHeaders = new Headers();
        private final Headers responseHeaders = new Headers();

        FakeExchange(String cookie) {
            if (cookie != null) {
                requestHeaders.add("Cookie", cookie);
            }
        }

        @Override public Headers getRequestHeaders() { return requestHeaders; }
        @Override public Headers getResponseHeaders() { return responseHeaders; }
        @Override public URI getRequestURI() { return URI.create("/"); }
        @Override public String getRequestMethod() { return "GET"; }
        @Override public HttpContext getHttpContext() { return null; }
        @Override public void close() { }
        @Override public InputStream getRequestBody() { return new ByteArrayInputStream(new byte[0]); }
        @Override public OutputStream getResponseBody() { return new ByteArrayOutputStream(); }
        @Override public void sendResponseHeaders(int rCode, long responseLength) { }
        @Override public InetSocketAddress getRemoteAddress() { return null; }
        @Override public int getResponseCode() { return -1; }
        @Override public InetSocketAddress getLocalAddress() { return null; }
        @Override public String getProtocol() { return "HTTP/1.1"; }
        @Override public Object getAttribute(String name) { return null; }
        @Override public void setAttribute(String name, Object value) { }
        @Override public void setStreams(InputStream i, OutputStream o) { }
        @Override public HttpPrincipal getPrincipal() { return null; }
    }

    @Test
    void forgedSessionIdIsNotAdopted() throws Exception {
        String forged = "ATTACKERCHOSEN00000000000000000"; // wrong length/charset for a server id
        Session session = new ServerRequest(new FakeExchange("JSESSIONID=" + forged)).getSession();
        assertNotEquals(forged, session.getId());
        assertTrue(SessionManager.isValidSessionId(session.getId()));
    }

    @Test
    void wellFormedButUnknownSessionIdIsNotAdopted() throws Exception {
        String chosen = "0123456789ABCDEF0123456789ABCDEF";
        assertNull(SessionManager.getInstance().getSession(chosen, false));
        Session session = new ServerRequest(new FakeExchange("JSESSIONID=" + chosen)).getSession();
        assertNotEquals(chosen, session.getId());
        assertNull(SessionManager.getInstance().getSession(chosen, false));
    }

    @Test
    void knownSessionIdIsReused() throws Exception {
        Session created = new ServerRequest(new FakeExchange(null)).getSession();
        Session again = new ServerRequest(new FakeExchange("JSESSIONID=" + created.getId())).getSession();
        assertEquals(created.getId(), again.getId());
    }

    @Test
    void regenerationChangesIdKeepsAttributesAndIssuesCookie() throws Exception {
        FakeExchange exchange = new FakeExchange(null);
        ServerRequest request = new ServerRequest(exchange);
        Session before = request.getSession();
        before.setAttribute("user", "alice");

        Session after = request.regenerateSession();

        assertNotEquals(before.getId(), after.getId());
        assertEquals("alice", after.getAttribute("user"));
        assertNull(SessionManager.getInstance().getSession(before.getId(), false), "old id must be invalid");
        assertEquals(after.getId(), request.getSession().getId());

        List<String> cookies = exchange.getResponseHeaders().get("Set-Cookie");
        assertNotNull(cookies);
        assertEquals(1, cookies.size());
        assertTrue(cookies.get(0).startsWith("JSESSIONID=" + after.getId()), cookies.get(0));
    }

    @Test
    void throwingListenerDoesNotBreakSessionEvents() {
        SessionManager manager = SessionManager.getInstance();
        manager.addListener(event -> {
            throw new IllegalStateException("boom");
        });
        assertDoesNotThrow(() -> manager.getSession(SessionManager.newSessionId(), true));
    }
}
