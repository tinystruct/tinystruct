package org.tinystruct.http;

import com.sun.net.httpserver.HttpContext;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpPrincipal;
import org.junit.jupiter.api.Test;
import org.tinystruct.ApplicationException;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class ServerResponseByteBufferTest {

    @Test
    void writeAndFlushHeapBufferUsesBackingArrayWithoutCopy() throws Exception {
        byte[] backing = "prefix-hello zero-copy-suffix".getBytes(StandardCharsets.UTF_8);
        // Slice to "hello zero-copy"
        ByteBuffer buffer = ByteBuffer.wrap(backing, 7, 15).slice();

        StubHttpExchange exchange = new StubHttpExchange();
        ServerResponse response = new ServerResponse(exchange);

        response.writeAndFlush(buffer);

        assertEquals(200, exchange.statusCode);
        assertEquals(15L, exchange.responseLength);
        assertEquals("hello zero-copy", exchange.body.toString(StandardCharsets.UTF_8));
        assertFalse(buffer.hasRemaining());
        assertEquals(1, exchange.capturedArrays.size());
        assertSame(backing, exchange.capturedArrays.get(0), "Heap ByteBuffer should write directly from backing array");
    }

    @Test
    void writeAndFlushDirectBufferWritesAllChunks() throws Exception {
        byte[] payload = new byte[20_000];
        for (int i = 0; i < payload.length; i++) {
            payload[i] = (byte) (i % 251);
        }
        ByteBuffer direct = ByteBuffer.allocateDirect(payload.length);
        direct.put(payload);
        direct.flip();

        StubHttpExchange exchange = new StubHttpExchange();
        ServerResponse response = new ServerResponse(exchange);

        response.writeAndFlush(direct);

        assertEquals(200, exchange.statusCode);
        assertEquals((long) payload.length, exchange.responseLength);
        assertArrayEquals(payload, exchange.body.toByteArray());
        assertFalse(direct.hasRemaining());
    }

    @Test
    void writeAndFlushReadOnlyBuffer() throws Exception {
        byte[] payload = "read-only-payload".getBytes(StandardCharsets.UTF_8);
        ByteBuffer readOnly = ByteBuffer.wrap(payload).asReadOnlyBuffer();

        StubHttpExchange exchange = new StubHttpExchange();
        ServerResponse response = new ServerResponse(exchange);

        response.writeAndFlush(readOnly);

        assertEquals(200, exchange.statusCode);
        assertEquals((long) payload.length, exchange.responseLength);
        assertArrayEquals(payload, exchange.body.toByteArray());
        assertFalse(readOnly.hasRemaining());
    }

    @Test
    void writeAndFlushNullAndEmptyBuffers() throws Exception {
        StubHttpExchange nullExchange = new StubHttpExchange();
        ServerResponse nullResponse = new ServerResponse(nullExchange);
        nullResponse.writeAndFlush((ByteBuffer) null);
        assertEquals(200, nullExchange.statusCode);
        assertEquals(0L, nullExchange.responseLength);
        assertEquals(0, nullExchange.body.size());

        StubHttpExchange emptyExchange = new StubHttpExchange();
        ServerResponse emptyResponse = new ServerResponse(emptyExchange);
        emptyResponse.writeAndFlush(ByteBuffer.allocate(0));
        assertEquals(200, emptyExchange.statusCode);
        assertEquals(0L, emptyExchange.responseLength);
        assertEquals(0, emptyExchange.body.size());
    }

    @Test
    void defaultInterfaceMethodDelegatesToByteArrayWriteAndFlush() throws Exception {
        List<byte[]> written = new ArrayList<>();
        Response<Object, Object> customResponse = new Response<Object, Object>() {
            @Override public ResponseStatus status() { return ResponseStatus.OK; }
            @Override public Response<Object, Object> setStatus(ResponseStatus status) { return this; }
            @Override public Headers headers() { return new Headers(); }
            @Override public void addHeader(String header, Object value) {}
            @Override public void addCookie(Cookie cookie) {}
            @Override public void sendRedirect(String url) {}
            @Override public void writeAndFlush(byte[] bytes) { written.add(bytes); }
            @Override public Object get() { return null; }
            @Override public void close() {}
            @Override public Version version() { return Version.HTTP1_1; }
            @Override public void setVersion(Version version) {}
        };

        ByteBuffer buf = ByteBuffer.wrap("default-path".getBytes(StandardCharsets.UTF_8));
        customResponse.writeAndFlush(buf);
        customResponse.writeAndFlush(ByteBuffer.allocate(0));
        customResponse.writeAndFlush((ByteBuffer) null);

        assertFalse(buf.hasRemaining());
        assertEquals(3, written.size());
        assertEquals("default-path", new String(written.get(0), StandardCharsets.UTF_8));
        assertEquals(0, written.get(1).length);
        assertNull(written.get(2));
    }

    private static final class StubHttpExchange extends HttpExchange {
        int statusCode = -1;
        long responseLength = Long.MIN_VALUE;
        final ByteArrayOutputStream body = new ByteArrayOutputStream();
        final List<byte[]> capturedArrays = new ArrayList<>();
        final com.sun.net.httpserver.Headers responseHeaders = new com.sun.net.httpserver.Headers();

        private final OutputStream capturingStream = new OutputStream() {
            @Override
            public void write(int b) {
                body.write(b);
            }

            @Override
            public void write(byte[] b, int off, int len) {
                capturedArrays.add(b);
                body.write(b, off, len);
            }
        };

        @Override public com.sun.net.httpserver.Headers getRequestHeaders() { return new com.sun.net.httpserver.Headers(); }
        @Override public com.sun.net.httpserver.Headers getResponseHeaders() { return responseHeaders; }
        @Override public URI getRequestURI() { return URI.create("/"); }
        @Override public String getRequestMethod() { return "GET"; }
        @Override public HttpContext getHttpContext() { return null; }
        @Override public void close() {}
        @Override public InputStream getRequestBody() { return InputStream.nullInputStream(); }
        @Override public OutputStream getResponseBody() { return capturingStream; }
        @Override public void sendResponseHeaders(int rCode, long responseLength) throws IOException {
            this.statusCode = rCode;
            this.responseLength = responseLength;
        }
        @Override public InetSocketAddress getRemoteAddress() { return null; }
        @Override public int getResponseCode() { return statusCode; }
        @Override public InetSocketAddress getLocalAddress() { return null; }
        @Override public String getProtocol() { return "HTTP/1.1"; }
        @Override public Object getAttribute(String name) { return null; }
        @Override public void setAttribute(String name, Object value) {}
        @Override public void setStreams(InputStream i, OutputStream o) {}
        @Override public HttpPrincipal getPrincipal() { return null; }
    }
}
