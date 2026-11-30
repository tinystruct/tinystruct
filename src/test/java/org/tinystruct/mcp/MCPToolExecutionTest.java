package org.tinystruct.mcp;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.tinystruct.ApplicationException;
import org.tinystruct.data.component.Builder;
import org.tinystruct.data.component.Builders;
import org.tinystruct.system.Settings;
import org.tinystruct.system.annotation.Action;
import org.tinystruct.system.annotation.Argument;

import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Local execution of MCP tools: overload dispatch, argument binding and schema validation.
 */
public class MCPToolExecutionTest {

    private MCPServer server;

    @BeforeEach
    public void setUp() {
        server = new MCPServer();
        server.setConfiguration(new Settings());
        server.init();
    }

    private JsonRpcResponse call(String tool, Builder arguments) {
        JsonRpcRequest request = new JsonRpcRequest();
        request.setId("1");
        Builder params = new Builder();
        params.put("name", tool);
        params.put("arguments", arguments);
        request.setParams(params);
        JsonRpcResponse response = new JsonRpcResponse();
        server.handleCallTool(request, response);
        return response;
    }

    private static String text(JsonRpcResponse response) {
        Builders content = (Builders) response.getResult().get("content");
        return String.valueOf(content.get(0).get("text"));
    }

    private static boolean isError(JsonRpcResponse response) {
        return response.getError() != null || Boolean.TRUE.equals(response.getResult().get("isError"));
    }

    // ------------------------------------------------------------------ overloads

    public static class SideEffectTool {
        final AtomicInteger runs = new AtomicInteger();

        @Action(value = "effect/write", description = "Writes, then fails", arguments = {
                @Argument(key = "value", description = "Value", type = "string")})
        public String writeThenFail(String value) {
            runs.incrementAndGet();
            throw new IllegalStateException("failed after writing " + value);
        }

        // Both overloads accept the same arguments and fail after their side effect, so the
        // outcome does not depend on the (unspecified) order of getDeclaredMethods().
        @Action(value = "effect/write", description = "Also writes, then fails", arguments = {
                @Argument(key = "value", description = "Value", type = "string")})
        public String writeThenFailToo(String value) {
            runs.incrementAndGet();
            throw new IllegalStateException("also failed after writing " + value);
        }
    }

    @Test
    public void overloadThatFailsAtRuntimeIsNotRetriedWithAnotherOverload() {
        SideEffectTool tool = new SideEffectTool();
        server.registerTool(tool);
        Builder args = new Builder();
        args.put("value", "x");

        JsonRpcResponse response = call("effect/write", args);

        assertEquals(1, tool.runs.get(), "the tool must run exactly once");
        assertTrue(isError(response), "the runtime failure must be reported");
    }

    public static class SearchTool {
        @Action(value = "search", description = "By query", arguments = {
                @Argument(key = "query", description = "Query", type = "string")})
        public String byQuery(String query) {
            return "query:" + query;
        }

        @Action(value = "search", description = "By id", arguments = {
                @Argument(key = "id", description = "Id", type = "integer")})
        public String byId(int id) {
            return "id:" + id;
        }
    }

    @Test
    public void overloadIsChosenByTheArgumentsItAccepts() {
        server.registerTool(new SearchTool());
        Builder byId = new Builder();
        byId.put("id", 7);
        Builder byQuery = new Builder();
        byQuery.put("query", "tinystruct");

        assertEquals("id:7", text(call("search", byId)));
        assertEquals("query:tinystruct", text(call("search", byQuery)));
    }

    // ------------------------------------------------------------------ argument binding

    public static class OrderTool {
        @Action(value = "minus", description = "a - b", arguments = {
                @Argument(key = "b", description = "Subtrahend", type = "number"),
                @Argument(key = "a", description = "Minuend", type = "number")})
        public double minus(double a, double b) {
            return a - b;
        }
    }

    @Test
    public void argumentsAreBoundByNameWhenDeclaredInADifferentOrder() {
        server.registerTool(new OrderTool());
        Builder args = new Builder();
        args.put("a", 10);
        args.put("b", 3);

        assertEquals("7.0", text(call("minus", args)));
    }

    // ------------------------------------------------------------------ local or remote

    /** Records remote calls instead of sending them. */
    static class RecordingClient extends MCPClient {
        String calledTool;

        RecordingClient() {
            super("http://localhost:1", null);
        }

        @Override
        public Object callTool(String name, Builder parameters) {
            calledTool = name;
            return "remote:" + name;
        }
    }

    @Test
    public void localToolWithoutALocalImplementationUsesItsClient() throws MCPException {
        RecordingClient client = new RecordingClient();
        MCPTool tool = new MCPTool("remote-capable", "d", null, client, true);

        assertEquals("remote:remote-capable", tool.execute(new Builder()));
        assertEquals("remote-capable", client.calledTool);
    }

    @Test
    public void localImplementationStillWinsWhenTheToolAlsoHasAClient() throws MCPException {
        RecordingClient client = new RecordingClient();
        MCPTool tool = new MCPTool("calc", "d", null, client, true) {
            @Override
            protected Object executeLocally(Builder builder) {
                return "local";
            }
        };

        assertEquals("local", tool.execute(new Builder()));
        assertNull(client.calledTool, "the client must not be used");
    }

    @Test
    public void toolWithNeitherLocalSupportNorAClientExplainsWhy() {
        MCPTool tool = new MCPTool("orphan", "d", null, null, false);

        MCPException e = assertThrows(MCPException.class, () -> tool.execute(new Builder()));
        assertTrue(e.getMessage().contains("no MCP client"), e.getMessage());
    }

    // ------------------------------------------------------------------ registration

    public static class BaseTool {
        @Action(value = "base/ping", description = "Inherited action")
        public String ping() {
            return "pong";
        }

        @Action(value = "base/hidden", description = "Private in the superclass")
        private String hidden() {
            return "hidden";
        }
    }

    public static class DerivedTool extends BaseTool {
        @Action(value = "derived/hello", description = "Own action")
        public String hello() {
            return "hello";
        }

        @Action(value = "derived/secret", description = "Private")
        private String secret() {
            return "secret";
        }

        @Action(value = "derived/protected", description = "Protected")
        protected String guarded() {
            return "protected";
        }

        @Action(value = "derived/package", description = "Package-private")
        String internal() {
            return "package";
        }
    }

    @Test
    public void onlyDeclaredActionsAreRegisteredAndPrivateActionsCannotBeCalled() {
        server.registerTool(new DerivedTool());

        assertTrue(server.toolMethods.containsKey("derived/hello"));
        assertEquals("hello", text(call("derived/hello", new Builder())));
        assertFalse(server.toolMethods.containsKey("base/ping"), "inherited @Action must not be registered");
        assertFalse(server.toolMethods.containsKey("base/hidden"), "inherited private @Action must not be registered");

        assertTrue(isError(call("derived/secret", new Builder())), "private @Action must not be callable");
        assertNotNull(call("base/hidden", new Builder()).getError(), "inherited private @Action must not be callable");
    }

    @Test
    public void registeringParentAndChildDoesNotDuplicateActions() {
        server.registerTool(new BaseTool());
        server.registerTool(new DerivedTool());

        assertEquals(1, server.toolMethods.get("base/ping").size(), "base/ping must be registered once");
        assertEquals(1, server.toolMethods.get("derived/hello").size(), "derived/hello must be registered once");
        assertEquals("pong", text(call("base/ping", new Builder())));
        assertTrue(isError(call("base/hidden", new Builder())), "private @Action must not be callable");
    }

    // ------------------------------------------------------------------ schema validation

    private static Builder parsedSchema() throws ApplicationException {
        Builder schema = new Builder();
        schema.parse("{\"type\":\"object\",\"properties\":{\"mode\":{\"type\":\"string\",\"enum\":[\"fast\",\"safe\"]}},"
                + "\"required\":[\"mode\"]}");
        return schema;
    }

    @Test
    public void requiredParametersFromAParsedSchemaAreEnforced() throws ApplicationException {
        MCPException e = assertThrows(MCPException.class,
                () -> MCPTool.validateParameters(new Builder(), parsedSchema(), "t"));
        assertTrue(e.getMessage().contains("Missing required parameter: mode"), e.getMessage());
    }

    @Test
    public void enumValuesFromAParsedSchemaAreEnforced() throws ApplicationException {
        Builder args = new Builder();
        args.put("mode", "reckless");
        MCPException e = assertThrows(MCPException.class,
                () -> MCPTool.validateParameters(args, parsedSchema(), "t"));
        assertTrue(e.getMessage().contains("invalid value"), e.getMessage());

        Builder ok = new Builder();
        ok.put("mode", "safe");
        assertDoesNotThrow(() -> MCPTool.validateParameters(ok, parsedSchema(), "t"));
    }

    @Test
    public void mergingParsedSchemasKeepsParametersRequiredByAllOverloads() throws ApplicationException {
        Builder first = new Builder();
        first.parse("{\"type\":\"object\",\"properties\":{\"q\":{\"type\":\"string\"}},\"required\":[\"q\"]}");
        Builder second = new Builder();
        second.parse("{\"type\":\"object\",\"properties\":{\"q\":{\"type\":\"string\"},\"limit\":{\"type\":\"integer\"}},"
                + "\"required\":[\"q\",\"limit\"]}");

        Builder merged = SchemaGenerator.mergeSchemas(List.of(first, second));

        assertArrayEquals(new String[]{"q"}, (String[]) merged.get("required"),
                "required: " + Arrays.toString((String[]) merged.get("required")));
    }
}
