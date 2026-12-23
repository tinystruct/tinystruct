package org.tinystruct.mcp;

import org.junit.jupiter.api.Test;
import org.tinystruct.ApplicationContext;
import org.tinystruct.ApplicationException;
import org.tinystruct.data.component.Builder;
import org.tinystruct.http.Header;
import org.tinystruct.http.Headers;
import org.tinystruct.http.Request;
import org.tinystruct.http.Response;
import org.tinystruct.http.ResponseStatus;

import java.util.logging.Level;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class MCPSecurityRegressionTest {

    @Test
    void unauthenticatedSseConnectIsRejectedWith401() {
        MCPServer app = new MCPServer();
        ApplicationContext ctx = new ApplicationContext();
        app.setContext(ctx);
        app.authHandler = new AuthorizationHandler("top-secret-mcp-token");

        Request request = mock(Request.class);
        Response response = mock(Response.class);
        Headers headers = new Headers();
        // Attacker supplies Mcp-Conversation-Id without valid Authorization header
        headers.add(Header.value0f(MCPSpecification.Http.CONVERSATION_ID).set("hijacked-conv"));
        when(request.headers()).thenReturn(headers);

        // An exception, not an error payload: servers that ignore the response status must still
        // refuse to open the stream.
        ApplicationException e = assertThrows(ApplicationException.class,
                () -> app.handleSseConnect(request, response));

        assertEquals(401, e.getStatus());
        verify(response).setStatus(ResponseStatus.UNAUTHORIZED);
        assertNull(ctx.getAttribute("sse.push.manager"),
                "Unauthorized SSE request must not register MCPPushManager in context");
        assertNull(ctx.getAttribute(MCPSpecification.Http.CONVERSATION_ID),
                "Unauthorized SSE request must not set conversation ID");
    }

    @Test
    void authenticatedSseConnectDoesNotMutateGlobalPushManagerIdentifier() throws ApplicationException {
        MCPServer app = new MCPServer();
        ApplicationContext ctx = new ApplicationContext();
        app.setContext(ctx);
        app.authHandler = new AuthorizationHandler("valid-secret-token");

        // Ensure clean starting state on singleton
        MCPPushManager.getInstance().setIdentifier("");

        Request request = mock(Request.class);
        Response response = mock(Response.class);
        Headers headers = new Headers();
        headers.add(Header.AUTHORIZATION.set("valid-secret-token"));
        headers.add(Header.value0f(MCPSpecification.Http.CONVERSATION_ID).set("conv-alpha"));
        when(request.headers()).thenReturn(headers);

        Builder result = app.handleSseConnect(request, response);

        assertEquals("connect", result.get("type"));
        assertEquals("conv-alpha", ctx.getAttribute(MCPSpecification.Http.CONVERSATION_ID));
        assertSame(MCPPushManager.getInstance(), ctx.getAttribute("sse.push.manager"));

        // Verify a client registered under "sess-1" can still be removed by "sess-1"
        // (would fail if global identifier had been mutated to "conv-alpha" and later overwritten)
        Response sseOut = mock(Response.class);
        try {
            Object reg = MCPPushManager.getInstance().register("sess-security-test", sseOut);
            assertNotNull(reg);
            assertTrue(MCPPushManager.getInstance().getClientIds().contains("sess-security-test"),
                    "SSE registration key must not be prefixed by another request's conversationId");
        } finally {
            MCPPushManager.getInstance().remove("sess-security-test");
        }
    }

    /** Connects to the SSE endpoint as session {@code sessionId}; returns the key the server registers. */
    private static String sseConnect(MCPServer app, String sessionId, String conversationId) throws ApplicationException {
        ApplicationContext ctx = new ApplicationContext();
        ctx.setId(sessionId);
        app.setContext(ctx);
        Request request = mock(Request.class);
        Headers headers = new Headers();
        headers.add(Header.AUTHORIZATION.set("valid-secret-token"));
        if (conversationId != null) {
            headers.add(Header.value0f(MCPSpecification.Http.CONVERSATION_ID).set(conversationId));
        }
        when(request.headers()).thenReturn(headers);
        app.handleSseConnect(request, mock(Response.class));
        // Every server registers the stream under context.getId() after the action returns.
        return ctx.getId();
    }

    @Test
    void conversationsOfOneSessionGetSeparateStreams() throws ApplicationException {
        MCPServer app = new MCPServer();
        app.authHandler = new AuthorizationHandler("valid-secret-token");
        MCPPushManager manager = MCPPushManager.getInstance();

        String keyA = sseConnect(app, "sess-multi", "conv-a");
        String keyB = sseConnect(app, "sess-multi", "conv-b");
        String keyDefault = sseConnect(app, "sess-multi", null);
        String otherSession = sseConnect(app, "sess-other", "conv-a");
        assertEquals("sess-multi#conv-a", keyA);
        assertEquals("sess-multi#conv-b", keyB);
        assertEquals("sess-multi", keyDefault);
        assertEquals("sess-other#conv-a", otherSession);

        try {
            for (String key : new String[]{keyA, keyB, keyDefault, otherSession}) {
                assertNotNull(manager.register(key, mock(Response.class)), "Each stream registers on its own: " + key);
            }

            // Closing one conversation leaves the session's other streams open.
            manager.remove("sess-multi", "conv-a");
            assertFalse(manager.getClientIds().contains(keyA));
            assertTrue(manager.getClientIds().contains(keyB));
            assertTrue(manager.getClientIds().contains(keyDefault));

            // Ending the session closes all of its streams, and only those.
            manager.removeSession("sess-multi");
            assertFalse(manager.getClientIds().contains(keyB));
            assertFalse(manager.getClientIds().contains(keyDefault));
            assertTrue(manager.getClientIds().contains(otherSession));
        } finally {
            manager.removeSession("sess-multi");
            manager.removeSession("sess-other");
        }
    }

    @Test
    void invalidConversationIdIsRejected() {
        MCPServer app = new MCPServer();
        app.authHandler = new AuthorizationHandler("valid-secret-token");
        for (String bad : new String[]{"a#b", "x y", "line\r\nbreak", "x".repeat(129)}) {
            ApplicationException e = assertThrows(ApplicationException.class, () -> sseConnect(app, "sess-bad", bad),
                    "Conversation id must be rejected: " + bad);
            assertEquals(400, e.getStatus());
        }
    }

    @Test
    void loggingSetLevelDoesNotMutateJvmRootLogger() {
        Logger rootLogger = Logger.getLogger("");
        Logger mcpLogger = Logger.getLogger("org.tinystruct.mcp");
        Level originalRootLevel = rootLogger.getLevel();
        Level originalMcpLevel = mcpLogger.getLevel();

        try {
            MCPServer app = new MCPServer();
            JsonRpcRequest rpcReq = new JsonRpcRequest();
            rpcReq.setId("log-1");
            Builder params = new Builder();
            params.put("level", "OFF");
            rpcReq.setParams(params);

            JsonRpcResponse rpcResp = new JsonRpcResponse();
            app.handleLoggingSetLevel(rpcReq, rpcResp);

            assertNull(rpcResp.getError());
            assertEquals(Level.OFF, mcpLogger.getLevel());
            assertEquals(originalRootLevel, rootLogger.getLevel(),
                    "MCP logging/setLevel must never tamper with the JVM root logger");
        } finally {
            rootLogger.setLevel(originalRootLevel);
            mcpLogger.setLevel(originalMcpLevel);
        }
    }

    @Test
    void authorizationHandlerConstantTimeComparison() {
        AuthorizationHandler handler = new AuthorizationHandler("secret-token-123");
        assertTrue(handler.authenticate("secret-token-123"));
        assertFalse(handler.authenticate("secret-token-124"));
        assertFalse(handler.authenticate("secret-token"));
        assertFalse(handler.authenticate("secret-token-123-extra"));
        assertFalse(handler.authenticate(null));
    }
}
