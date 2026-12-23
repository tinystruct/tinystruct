package org.tinystruct.system;

import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpContext;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpPrincipal;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.reflect.Constructor;
import java.net.InetSocketAddress;
import java.net.URI;

import static org.junit.jupiter.api.Assertions.*;

class HttpServerCorsSecurityTest {

    private Settings settings;
    private String prevOrigins;
    private String prevCredentials;

    static final class CorsExchange extends HttpExchange {
        private final Headers reqHeaders = new Headers();
        private final Headers respHeaders = new Headers();
        private final String method;
        private final URI uri;
        private int status = -1;

        CorsExchange(String method, String origin) {
            this.method = method;
            this.uri = URI.create("/");
            if (origin != null) {
                this.reqHeaders.set("Origin", origin);
            }
        }

        @Override public Headers getRequestHeaders() { return reqHeaders; }
        @Override public Headers getResponseHeaders() { return respHeaders; }
        @Override public URI getRequestURI() { return uri; }
        @Override public String getRequestMethod() { return method; }
        @Override public HttpContext getHttpContext() { return null; }
        @Override public void close() { }
        @Override public InputStream getRequestBody() { return new ByteArrayInputStream(new byte[0]); }
        @Override public OutputStream getResponseBody() { return new ByteArrayOutputStream(); }
        @Override public void sendResponseHeaders(int rCode, long responseLength) { this.status = rCode; }
        @Override public InetSocketAddress getRemoteAddress() { return null; }
        @Override public int getResponseCode() { return status; }
        @Override public InetSocketAddress getLocalAddress() { return null; }
        @Override public String getProtocol() { return "HTTP/1.1"; }
        @Override public Object getAttribute(String name) { return null; }
        @Override public void setAttribute(String name, Object value) { }
        @Override public void setStreams(InputStream i, OutputStream o) { }
        @Override public HttpPrincipal getPrincipal() { return null; }
    }

    @BeforeEach
    void saveCorsSettings() {
        settings = new Settings();
        prevOrigins = settings.getProperties().getProperty("cors.allowed.origins");
        prevCredentials = settings.getProperties().getProperty("cors.allow.credentials");
    }

    @AfterEach
    void restoreCorsSettings() {
        if (prevOrigins == null) {
            settings.remove("cors.allowed.origins");
        } else {
            settings.set("cors.allowed.origins", prevOrigins);
        }
        if (prevCredentials == null) {
            settings.remove("cors.allow.credentials");
        } else {
            settings.set("cors.allow.credentials", prevCredentials);
        }
    }

    private HttpHandler newDefaultHttpHandler() throws Exception {
        HttpServer server = new HttpServer();
        Class<?> handlerClass = Class.forName("org.tinystruct.system.HttpServer$DefaultHttpHandler");
        Constructor<?> ctor = handlerClass.getDeclaredConstructor(HttpServer.class, Settings.class);
        ctor.setAccessible(true);
        return (HttpHandler) ctor.newInstance(server, settings);
    }

    @Test
    void credentialsWithWildcardOrEmptyOriginsNeverReflectsArbitraryOrigin() throws Exception {
        HttpHandler handler = newDefaultHttpHandler();

        // Case 1: cors.allow.credentials=true + cors.allowed.origins=*
        settings.set("cors.allow.credentials", "true");
        settings.set("cors.allowed.origins", "*");
        CorsExchange wildcardEx = new CorsExchange("OPTIONS", "https://evil.example");
        handler.handle(wildcardEx);
        assertEquals(204, wildcardEx.getResponseCode());
        assertNull(wildcardEx.getResponseHeaders().getFirst("Access-Control-Allow-Origin"),
                "Wildcard + credentials must NOT reflect untrusted Origin");
        assertNull(wildcardEx.getResponseHeaders().getFirst("Access-Control-Allow-Credentials"),
                "Wildcard + credentials must NOT emit Access-Control-Allow-Credentials");

        // Case 2: cors.allow.credentials=true + unconfigured cors.allowed.origins
        settings.remove("cors.allowed.origins");
        CorsExchange emptyEx = new CorsExchange("OPTIONS", "https://evil.example");
        handler.handle(emptyEx);
        assertNull(emptyEx.getResponseHeaders().getFirst("Access-Control-Allow-Origin"));
        assertNull(emptyEx.getResponseHeaders().getFirst("Access-Control-Allow-Credentials"));
    }

    @Test
    void credentialsWithExplicitAllowlistAllowsOnlyListedOrigins() throws Exception {
        HttpHandler handler = newDefaultHttpHandler();
        settings.set("cors.allow.credentials", "true");
        settings.set("cors.allowed.origins", "https://app.example.com, https://admin.example.com");

        // Allowed origin -> reflected + credentials=true + Vary: Origin
        CorsExchange allowedEx = new CorsExchange("OPTIONS", "https://app.example.com");
        handler.handle(allowedEx);
        assertEquals("https://app.example.com", allowedEx.getResponseHeaders().getFirst("Access-Control-Allow-Origin"));
        assertEquals("true", allowedEx.getResponseHeaders().getFirst("Access-Control-Allow-Credentials"));
        assertEquals("Origin", allowedEx.getResponseHeaders().getFirst("Vary"));

        // Disallowed origin -> neither Allow-Origin nor Allow-Credentials emitted
        CorsExchange blockedEx = new CorsExchange("OPTIONS", "https://attacker.example.com");
        handler.handle(blockedEx);
        assertNull(blockedEx.getResponseHeaders().getFirst("Access-Control-Allow-Origin"));
        assertNull(blockedEx.getResponseHeaders().getFirst("Access-Control-Allow-Credentials"));
    }

    @Test
    void defaultUncredentialedCorsEmitsWildcardInsteadOfEchoingOrigin() throws Exception {
        HttpHandler handler = newDefaultHttpHandler();
        settings.remove("cors.allow.credentials");
        settings.remove("cors.allowed.origins");

        CorsExchange ex = new CorsExchange("OPTIONS", "https://any.example.com");
        handler.handle(ex);
        assertEquals("*", ex.getResponseHeaders().getFirst("Access-Control-Allow-Origin"));
        assertNull(ex.getResponseHeaders().getFirst("Access-Control-Allow-Credentials"));
    }
}
