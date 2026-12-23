package org.tinystruct.mcp;

import org.tinystruct.AbstractApplication;
import org.tinystruct.ApplicationException;
import org.tinystruct.data.component.Builder;
import org.tinystruct.data.component.Builders;
import org.tinystruct.http.*;
import org.tinystruct.system.annotation.Action;

import java.lang.reflect.Method;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.ArrayList;
import java.util.List;

import static org.tinystruct.mcp.MCPSpecification.*;

/**
 * MCP (Model Context Protocol) Application Handler
 * Implements the MCP protocol for machine control and monitoring.
 * Designed to work with both Tomcat and Netty HTTP servers.
 */
public abstract class MCPApplication extends AbstractApplication {
    private static final Logger LOGGER = Logger.getLogger(MCPApplication.class.getName());

    protected JsonRpcHandler jsonRpcHandler;
    protected AuthorizationHandler authHandler;

    protected final Map<String, SessionState> sessionStates = new ConcurrentHashMap<>();
    protected final Map<String, Object> sessionMap = new ConcurrentHashMap<>(); // sessionId -> user info or state
    private static final ThreadLocal<String> currentSessionId = new ThreadLocal<>();
    /** Conversation of the JSON-RPC request being handled on this thread. */
    private static final ThreadLocal<String> currentConversationId = new ThreadLocal<>();

    /**
     * The {@code Mcp-Conversation-Id} header of a request, or {@code null} if absent or empty.
     */
    private static String conversationIdOf(Request request) {
        if (request == null || request.headers() == null) {
            return null;
        }
        Object value = request.headers().get(Header.value0f(Http.CONVERSATION_ID));
        String id = value != null ? value.toString().trim() : "";
        return id.isEmpty() ? null : id;
    }

    /**
     * The conversation of the JSON-RPC request being handled, as returned to the client in
     * {@code Mcp-Conversation-Id}. Only set while {@code handleRpcRequest} runs.
     */
    protected String getConversationId() {
        return currentConversationId.get();
    }

    /**
     * Pushes a message to the SSE stream of the conversation that sent the current JSON-RPC
     * request. Other conversations of the same user session do not receive it.
     *
     * @param message the message to send
     */
    protected void pushToConversation(Builder message) {
        String sessionId = currentSessionId.get();
        if (sessionId != null) {
            MCPPushManager.getInstance().push(sessionId, currentConversationId.get(), message);
        }
    }

    // Generic registries for tools, resources, prompts, and custom RPC handlers
    protected final Map<String, MCPTool> tools = new java.util.concurrent.ConcurrentHashMap<>();
    protected final Map<String, MCPDataResource> resources = new java.util.concurrent.ConcurrentHashMap<>();
    protected final Map<String, MCPPrompt> prompts = new java.util.concurrent.ConcurrentHashMap<>();
    protected final Map<String, RpcMethodHandler> rpcHandlers = new java.util.concurrent.ConcurrentHashMap<>();
    protected final Map<String, List<MCPTool.ToolMethod>> toolMethods = new java.util.concurrent.ConcurrentHashMap<>();

    // Scheduled executor for cleaning up stale sessions
    private ScheduledExecutorService sessionCleanupWatchdog;

    /**
     * Initializes the MCP application, setting up authentication, SSE, JSON-RPC
     * handler,
     * and registering core protocol handlers. Subclasses should call super.init()
     * and
     * may register additional handlers for custom protocol extensions.
     */
    @Override
    public void init() {
        this.setTemplateRequired(false);
        // Generate a random auth token if not configured
        if (getConfiguration().get(Config.AUTH_TOKEN) == null || getConfiguration().get(Config.AUTH_TOKEN).isEmpty()) {
            String token = AuthorizationHandler.generateAuthToken();
            getConfiguration().set(Config.AUTH_TOKEN, token);
            LOGGER.info("Generated new MCP auth token (not logged; configure " + Config.AUTH_TOKEN + " to set a fixed token)");
        }
        this.authHandler = new AuthorizationHandler(getConfiguration().get(Config.AUTH_TOKEN),
                new org.tinystruct.http.security.TokenGuard(getConfiguration()));
        this.jsonRpcHandler = new JsonRpcHandler();

        // Register core protocol handlers
        this.registerRpcHandler(Methods.INITIALIZE, (req, res, app) -> app.handleInitialize(req, res));
        this.registerRpcHandler(Methods.LIST_TOOLS, (req, res, app) -> app.handleListTools(req, res));
        this.registerRpcHandler(Methods.CALL_TOOL, (req, res, app) -> app.handleCallTool(req, res));
        this.registerRpcHandler(Methods.LIST_RESOURCES, (req, res, app) -> app.handleListResources(req, res));
        this.registerRpcHandler(Methods.READ_RESOURCE, (req, res, app) -> app.handleReadResource(req, res));
        this.registerRpcHandler(Methods.LIST_PROMPTS, (req, res, app) -> app.handleListPrompts(req, res));
        this.registerRpcHandler(Methods.GET_PROMPT, (req, res, app) -> app.handleGetPrompt(req, res));
        this.registerRpcHandler(Methods.GET_CAPABILITIES, (req, res, app) -> app.handleGetCapabilities(req, res));
        this.registerRpcHandler(Methods.SHUTDOWN, (req, res, app) -> app.handleShutdown(req, res));
        this.registerRpcHandler(Methods.GET_STATUS, (req, res, app) -> app.handleGetStatus(req, res));
        this.registerRpcHandler(Methods.LOGGING_SET_LEVEL, (req, res, app) -> app.handleLoggingSetLevel(req, res));
        this.registerRpcHandler(Methods.PING, (req, res, app) -> app.handlePing(req, res));
        this.registerRpcHandler(Methods.INITIALIZED_NOTIFICATION, (req, res, app) -> {
            if (app.getSessionState() == SessionState.INITIALIZING) {
                app.setSessionState(SessionState.READY);
                res.setResult(null);
            } else {
                res.setError(new JsonRpcError(ErrorCodes.INVALID_REQUEST, "Not in initializing state"));
            }
        });
        this.registerRpcHandler(Methods.CANCELLED_NOTIFICATION, (req, res, app) -> {
            // Handle cancelled notification according to MCP specification
            Builder params = req.getParams();
            if (params != null) {
                String requestId = params.get("requestId") != null ? params.get("requestId").toString() : "unknown";
                String reason = params.get("reason") != null ? params.get("reason").toString() : "No reason provided";

                LOGGER.info("Received cancellation notification for request ID: " + requestId + ", reason: " + reason);

                // According to MCP spec, cancellation notifications should not send a response
                // They are "fire and forget" notifications
                res.setResult(null);
            } else {
                LOGGER.warning("Received cancellation notification without parameters");
                res.setResult(null);
            }
        });
        
        // Start session cleanup watchdog
        long timeoutMs = getSessionTimeoutMs();
        this.sessionCleanupWatchdog = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "mcp-session-cleanup");
            t.setDaemon(true);
            return t;
        });
        this.sessionCleanupWatchdog.scheduleAtFixedRate(this::cleanupStaleSessions, timeoutMs / 2, timeoutMs / 2, TimeUnit.MILLISECONDS);
    }
    
    private long getSessionTimeoutMs() {
        String timeoutStr = getConfiguration().getOrDefault(Config.SESSION_TIMEOUT, "1800"); // Default 30 min (1800s)
        try {
            return Long.parseLong(timeoutStr) * 1000L;
        } catch (NumberFormatException e) {
            LOGGER.warning("Invalid mcp.session.timeout value, using default 30 minutes");
            return 1800 * 1000L;
        }
    }
    
    private void cleanupStaleSessions() {
        long now = System.currentTimeMillis();
        long timeoutMs = getSessionTimeoutMs();
        List<String> staleSessions = new ArrayList<>();
        
        sessionMap.forEach((sessionId, sessionStartObj) -> {
            if (sessionStartObj instanceof Number) {
                long sessionStart = ((Number) sessionStartObj).longValue();
                if (now - sessionStart > timeoutMs) {
                    staleSessions.add(sessionId);
                }
            }
        });
        
        for (String sessionId : staleSessions) {
            sessionMap.remove(sessionId);
            sessionStates.remove(sessionId);
            LOGGER.info("Cleaned up stale MCP session: " + sessionId);
        }

        // Purge leftover states (e.g. DISCONNECTED) of sessions that no longer exist.
        // A missing state is equivalent to DISCONNECTED (see getSessionState()).
        sessionStates.keySet().removeIf(id -> !sessionMap.containsKey(id));
    }

    @Override
    public void destroy() {
        if (sessionCleanupWatchdog != null) {
            sessionCleanupWatchdog.shutdownNow();
        }
        super.destroy();
    }

    /**
     * Establish SSE connection and return endpoint information for subsequent POST requests.
     *
     * @param request  The HTTP request
     * @param response The HTTP response
     * @return endpoint information as a Builder
     * @throws ApplicationException with status 401 if the request is not authorized
     */
    @Action(value = Endpoints.SSE, mode = Action.Mode.HTTP_GET, description = "Establish SSE connection and return endpoint")
    public Builder handleSseConnect(Request request, Response response) throws ApplicationException {
        if (this.authHandler != null) {
            try {
                authHandler.validateAuthHeader(request);
            } catch (SecurityException e) {
                if (response != null) {
                    response.setStatus(ResponseStatus.UNAUTHORIZED);
                }
                // Throw rather than return an error payload: a server that only checks for an
                // exception (Tomcat, Undertow, Netty) would otherwise open the stream and
                // register the client, which then receives broadcasts without authenticating.
                ApplicationException unauthorized = new ApplicationException("Unauthorized", 401);
                unauthorized.initCause(e);
                throw unauthorized;
            }
        }

        String conversationId = conversationIdOf(request);
        if (conversationId != null) {
            if (!MCPPushManager.isValidConversationId(conversationId)) {
                throw new ApplicationException("Invalid " + Http.CONVERSATION_ID, 400);
            }
            if (getContext() != null) {
                getContext().setAttribute(Http.CONVERSATION_ID, conversationId);
                // Every server registers the stream under context.getId() after this action
                // returns. Giving each conversation its own key keeps one user session's
                // conversations on separate streams, without a global prefix they could overwrite.
                getContext().setId(MCPPushManager.streamKey(getContext().getId(), conversationId));
            }
        }
        // Signal to the SSE handler which push manager to use for this connection
        if (getContext() != null) {
            getContext().setAttribute("sse.push.manager", MCPPushManager.getInstance());
        }
        Builder initial = new Builder();
        initial.put("type", "connect");
        return initial;
    }

    /**
     * Handles the disconnection of an SSE connection.
     *
     * @param request  The HTTP request
     * @param response The HTTP response
     * @return The status message
     */
    @Action(value = Endpoints.SSE, mode = Action.Mode.HTTP_DELETE, description = "Disconnect SSE connection")
    public String handleSseDisconnect(Request request, Response response) {
        String sessionId = null;
        try {
            // Validate authentication
            authHandler.validateAuthHeader(request);

            // Session management: extract sessionId
            Object mcpSessionId = request.headers().get(Header.value0f(Http.SESSION_ID));
            if (mcpSessionId != null && !mcpSessionId.toString().isEmpty()) {
                sessionId = mcpSessionId.toString();
            } else {
                sessionId = request.getSession().getId();
            }

            if (sessionId != null) {
                currentSessionId.set(sessionId);
                try {
                    if (getSessionState() != SessionState.READY) {
                        response.setStatus(ResponseStatus.BAD_REQUEST);
                        return jsonRpcHandler.createErrorResponse("Not in ready state", ErrorCodes.NOT_INITIALIZED);
                    }
                    String conversationId = conversationIdOf(request);
                    if (conversationId != null) {
                        // Closing one conversation leaves the session and its other streams alone.
                        if (!MCPPushManager.isValidConversationId(conversationId)) {
                            response.setStatus(ResponseStatus.BAD_REQUEST);
                            return jsonRpcHandler.createErrorResponse("Invalid " + Http.CONVERSATION_ID, ErrorCodes.INVALID_REQUEST);
                        }
                        MCPPushManager.getInstance().remove(sessionId, conversationId);
                        return new Builder().put("status", "disconnected").toString();
                    }
                    disconnect(sessionId);
                } finally {
                    currentSessionId.remove();
                }
            }

            return new Builder().put("status", "disconnected").toString();
        } catch (SecurityException e) {
            response.setStatus(ResponseStatus.UNAUTHORIZED);
            return jsonRpcHandler.createErrorResponse("Unauthorized", ErrorCodes.UNAUTHORIZED);
        } catch (Exception e) {
            LOGGER.log(Level.SEVERE, "Disconnect failed", e);
            response.setStatus(ResponseStatus.INTERNAL_SERVER_ERROR);
            return jsonRpcHandler.createErrorResponse("Internal server error: " + e.getMessage(),
                    ErrorCodes.INTERNAL_ERROR);
        }
    }

    /**
     * Main entry point for handling JSON-RPC requests via Streamable HTTP POST.
     * Authenticates, parses, dispatches, and returns the response.
     *
     * @param request  The HTTP request
     * @param response The HTTP response
     * @return The JSON-RPC response as a string
     * @throws ApplicationException if an error occurs
     */
    @Action(value = Endpoints.SSE, mode = Action.Mode.HTTP_POST, description = "Main entry point for handling JSON-RPC requests via Streamable HTTP POST")
    public String handleRpcRequest(Request request, Response response) throws ApplicationException {
        long startTime = System.currentTimeMillis();
        String method = "unknown";
        String sessionId = null;
        try {
            // Validate authentication
            authHandler.validateAuthHeader(request);

            // Session management: extract or assign sessionId, and the conversation within it
            String conversationId = conversationIdOf(request);
            if (conversationId != null && MCPPushManager.isValidConversationId(conversationId)) {
                response.addHeader(Http.CONVERSATION_ID, conversationId);
                currentConversationId.set(conversationId);
            } else {
                // Missing, or not usable in a stream key / response header: offer a new conversation
                // id. This request itself has none, so pushToConversation uses the session's
                // default stream, which is where its SSE connection (if any) was registered.
                response.addHeader(Http.CONVERSATION_ID, UUID.randomUUID());
            }

            Object mcpSessionId = request.headers().get(Header.value0f(Http.SESSION_ID));
            if (mcpSessionId != null && !mcpSessionId.toString().isEmpty()) {
                sessionId = mcpSessionId.toString();
            } else {
                sessionId = request.getSession().getId();
            }
            response.addHeader(Http.SESSION_ID, sessionId);
            currentSessionId.set(sessionId);
            if (this.getContext() != null) {
                this.getContext().setId(sessionId);
            }

            // Parse the JSON-RPC request
            String requestBody = request.body();
            assert requestBody != null;
            LOGGER.fine("Received JSON: " + requestBody);
            if (!jsonRpcHandler.validateJsonRpcRequest(requestBody)) {
                response.setStatus(ResponseStatus.BAD_REQUEST);
                return jsonRpcHandler.createErrorResponse("Invalid JSON-RPC request", ErrorCodes.INVALID_REQUEST);
            }

            // Batch request support
            if (requestBody.trim().startsWith("[")) {
                return jsonRpcHandler.handleBatchRequest(requestBody, this::dispatch);
            }

            JsonRpcRequest rpcRequest = new JsonRpcRequest();
            rpcRequest.parse(requestBody);
            JsonRpcResponse jsonResponse = new JsonRpcResponse();
            method = rpcRequest.getMethod();
            dispatch(rpcRequest, jsonResponse);

            return jsonResponse.toString();
        } catch (SecurityException e) {
            response.setStatus(ResponseStatus.UNAUTHORIZED);
            return jsonRpcHandler.createErrorResponse("Unauthorized", ErrorCodes.UNAUTHORIZED);
        } catch (Exception e) {
            LOGGER.log(Level.SEVERE, "RPC request failed", e);
            response.setStatus(ResponseStatus.INTERNAL_SERVER_ERROR);
            return jsonRpcHandler.createErrorResponse("Internal server error: " + e.getMessage(),
                    ErrorCodes.INTERNAL_ERROR);
        } finally {
            currentSessionId.remove();
            currentConversationId.remove();
            long elapsed = System.currentTimeMillis() - startTime;
            LOGGER.info(String.format("MCP Request processed | Session: %s | Method: %s | Time: %dms", 
                    sessionId != null ? sessionId : "none", method, elapsed));
        }
    }

    /**
     * Dispatches a single JSON-RPC request to its registered handler.
     * <p>
     * An 'initialize' request moves the session into {@link SessionState#INITIALIZING}
     * only - it deliberately does NOT also mark the session READY, since that used to
     * happen unconditionally right after this same call, before the client had any
     * chance to complete the handshake with {@code notifications/initialized} (see the
     * handler registered in {@link #init()}). Every other successfully-routed method
     * still marks the session READY afterward, so clients that skip the
     * {@code notifications/initialized} notification (as {@link MCPClient} currently
     * does) continue to work exactly as before.
     * </p>
     *
     * @param rpcRequest   The parsed JSON-RPC request
     * @param jsonResponse The JSON-RPC response to populate
     */
    private void dispatch(JsonRpcRequest rpcRequest, JsonRpcResponse jsonResponse) {
        String method = rpcRequest.getMethod();
        String sessionId = currentSessionId.get();

        if (Methods.INITIALIZE.equals(method)) {
            if (sessionId != null) {
                sessionMap.put(sessionId, System.currentTimeMillis()); // Store session start time
            }
            setSessionState(SessionState.INITIALIZING);
        } else if (!Methods.PING.equals(method)) {
            // Every method other than initialize/ping requires an initialized session.
            if (sessionId == null || !sessionMap.containsKey(sessionId)
                    || getSessionState() == SessionState.DISCONNECTED) {
                jsonResponse.setId(rpcRequest.getId());
                jsonResponse.setError(new JsonRpcError(ErrorCodes.NOT_INITIALIZED, "Session not initialized"));
                return;
            }
            // Any activity keeps the session alive (not just ping).
            sessionMap.put(sessionId, System.currentTimeMillis());
        }

        RpcMethodHandler handler = rpcHandlers.get(method);
        if (handler != null) {
            handler.handle(rpcRequest, jsonResponse, this);
        } else {
            jsonResponse.setError(new JsonRpcError(ErrorCodes.METHOD_NOT_FOUND, "Method not found: " + method));
        }

        if (!Methods.INITIALIZE.equals(method)) {
            setSessionState(SessionState.READY);
        }
    }

    /**
     * Handles the 'initialize' JSON-RPC method.
     * Subclasses may override to customize initialization behavior.
     *
     * @param request  The JSON-RPC request
     * @param response The JSON-RPC response to populate
     */
    protected void handleInitialize(JsonRpcRequest request, JsonRpcResponse response) {
        // Set protocolVersion as required
        String protocolVersion = PROTOCOL_VERSION;

        // Build capabilities object as required by MCP
        Builder capabilities = new Builder();
        // logging capability
        capabilities.put("logging", new Builder());
        // prompts capability
        Builder prompts = new Builder();
        prompts.put("listChanged", true);
        capabilities.put("prompts", prompts);
        // resources capability
        Builder resources = new Builder();
        resources.put("subscribe", true);
        resources.put("listChanged", true);
        capabilities.put("resources", resources);
        // tools capability
        Builder tools = new Builder();
        tools.put("listChanged", true);
        capabilities.put("tools", tools);

        // Build serverInfo with name, title, and version
        Builder serverInfo = new Builder()
                .put("name", "tinystruct-mcp")
                .put("title", "tinystruct MCP Server")
                .put("version", version());

        // Build result object
        Builder result = new Builder()
                .put("protocolVersion", protocolVersion)
                .put("capabilities", capabilities)
                .put("serverInfo", serverInfo)
                .put("instructions", "Welcome to tinystruct MCP.");

        response.setId(request.getId());
        response.setResult(result);
    }

    /**
     * Handles the 'get-capabilities' JSON-RPC method.
     * Returns the protocol version, protocol ID, and supported features.
     *
     * @param request  The JSON-RPC request
     * @param response The JSON-RPC response to populate
     */
    protected void handleGetCapabilities(JsonRpcRequest request, JsonRpcResponse response) {
        Builder result = new Builder();
        result.put("version", version());
        result.put("protocol", PROTOCOL_ID);

        Builders features = new Builders();
        for (String feature : getFeatures()) {
            features.add(new Builder(feature));
        }
        result.put("features", features);

        response.setId(request.getId());
        response.setResult(result);
    }

    /**
     * Handles the 'shutdown' JSON-RPC method.
     * Closes all SSE connections and sets the session state to DISCONNECTED.
     *
     * @param request  The JSON-RPC request
     * @param response The JSON-RPC response to populate
     */
    protected void handleShutdown(JsonRpcRequest request, JsonRpcResponse response) {
        if (getSessionState() != SessionState.READY) {
            response.setError(new JsonRpcError(ErrorCodes.NOT_INITIALIZED, "Not in ready state"));
            return;
        }

        disconnect(currentSessionId.get());

        response.setId(request.getId());
        response.setResult(new Builder().put("status", "shutdown_complete"));
    }

    /**
     * Shutdown the session and clean up resources.
     *
     * @param sessionId The session ID to shutdown
     */
    protected void disconnect(String sessionId) {
        if (sessionId != null) {
            sessionMap.remove(sessionId);
            sessionStates.put(sessionId, SessionState.DISCONNECTED);
            // The session is over: close its default stream and those of all its conversations.
            MCPPushManager.getInstance().removeSession(sessionId);
            LOGGER.info("Shutdown session: " + sessionId);
        }
    }

    /**
     * Handles the 'get-status' JSON-RPC method.
     * Returns the current session state, session ID, and uptime.
     *
     * @param request  The JSON-RPC request
     * @param response The JSON-RPC response to populate
     */
    protected void handleGetStatus(JsonRpcRequest request, JsonRpcResponse response) {
        String sessionId = null;
        if (request.getParams() != null && request.getParams().get("sessionId") != null) {
            sessionId = request.getParams().get("sessionId").toString();
        }
        Builder result = new Builder();
        if (sessionId == null || !sessionMap.containsKey(sessionId)) {
            response.setError(new JsonRpcError(ErrorCodes.UNAUTHORIZED, "Invalid or missing sessionId"));
            return;
        }
        Object sessionStartObj = sessionMap.get(sessionId);
        long sessionStart;
        if (sessionStartObj instanceof Long) {
            sessionStart = (Long) sessionStartObj;
        } else if (sessionStartObj instanceof Number) {
            sessionStart = ((Number) sessionStartObj).longValue();
        } else {
            response.setError(new JsonRpcError(ErrorCodes.INTERNAL_ERROR, "Session start time invalid"));
            return;
        }
        result.put("state", getSessionState().toString());
        result.put("sessionId", sessionId);
        result.put("uptime", System.currentTimeMillis() - sessionStart);
        response.setId(request.getId());
        response.setResult(result);
    }
    
    /**
     * Handles the 'ping' JSON-RPC method.
     * The ping method can be used by clients or servers to verify that the
     * connection is still alive.
     * Returns an empty object per the MCP specification.
     * 
     * @param request  The JSON-RPC request
     * @param response The JSON-RPC response to populate
     */
    protected void handlePing(JsonRpcRequest request, JsonRpcResponse response) {
        // Update session activity timestamp to prevent timeout during long idle periods 
        // when clients rely solely on ping for keep-alive
        String sessionId = currentSessionId.get();
        if (sessionId != null && sessionMap.containsKey(sessionId)) {
            // we could track lastPingTime separately, but updating session map
            // effectively extends the session timeout window for active clients
            sessionMap.put(sessionId, System.currentTimeMillis());
        }
        
        response.setId(request.getId());
        response.setResult(new Builder());
    }

    /**
     * Returns the protocol version implemented by this application.
     *
     * @return The protocol version string
     */
    @Override
    public String version() {
        return PROTOCOL_VERSION;
    }

    /**
     * Returns the features/capabilities supported by this application.
     * Subclasses can override to provide dynamic features.
     *
     * @return An array of feature names
     */
    protected String[] getFeatures() {
        return Features.CORE_FEATURES;
    }

    /**
     * Registers a tool with the application.
     * Generates a schema for the tool and adds it to the registry.
     *
     * @param tool The tool to register
     */
    public void registerTool(MCPTool tool) {
        Class<? extends MCPTool> toolClass = tool.getClass();

        for (Method method : toolClass.getDeclaredMethods()) {
            Action action = method.getAnnotation(Action.class);
            if (action != null) {
                MCPTool.ToolMethod toolMethod = new MCPTool.ToolMethod(method, action, tool);
                toolMethods.computeIfAbsent(toolMethod.getName(), k -> new ArrayList<>()).add(toolMethod);
                LOGGER.info("Registered tool method: " + toolMethod.getName());
            }
        }

        // Always register the tool itself under its own name too - independent of whether it
        // also exposes @Action sub-methods. Both mechanisms are meant to coexist: e.g.
        // CalculatorTool exposes fine-grained "calculator/add"-style sub-methods AND is callable
        // as a single whole-tool "calculator" invocation (via executeLocally + an "operation"
        // parameter). Skipping this whenever sub-methods exist, as before, made the whole-tool
        // name unreachable through handleCallTool/handleListTools and MCPClient.executeResource.
        if (tool.getSchema() == null) {
            Builder builder = SchemaGenerator.generateSchema(toolClass);
            tool.setSchema(builder);
        }
        tools.put(tool.getName(), tool);
        LOGGER.info("Registered tool: " + tool.getName());
    }

    /**
     * Registers a tool with the application.
     * Can register any Object containing @Action-annotated methods,
     * or a direct MCPTool subclass.
     *
     * @param tool The tool object to register
     */
    public void registerTool(Object tool) {
        if (tool instanceof MCPTool) {
            registerTool((MCPTool) tool);
            return;
        }

        Class<?> toolClass = tool.getClass();
        for (Method method : toolClass.getDeclaredMethods()) {
            Action action = method.getAnnotation(Action.class);
            if (action != null) {
                MCPTool.ToolMethod toolMethod = new MCPTool.ToolMethod(method, action, tool);
                toolMethods.computeIfAbsent(toolMethod.getName(), k -> new ArrayList<>()).add(toolMethod);
                LOGGER.info("Registered tool method: " + toolMethod.getName());
            }
        }
    }

    /**
     * Registers a resource with the application.
     * Adds the resource to the registry.
     *
     * @param resource The resource to register
     */
    public void registerResource(MCPDataResource resource) {
        resources.put(resource.getName(), resource);
        LOGGER.info("Registered resource: " + resource.getName());
    }

    /**
     * Registers a prompt with the application.
     * Adds the prompt to the registry.
     *
     * @param prompt The prompt to register
     */
    public void registerPrompt(MCPPrompt prompt) {
        prompts.put(prompt.getName(), prompt);
        LOGGER.info("Registered prompt: " + prompt.getName());
    }

    /**
     * Registers a custom RPC method handler.
     *
     * @param method  The JSON-RPC method name
     * @param handler The handler implementation
     */
    protected void registerRpcHandler(String method, RpcMethodHandler handler) {
        rpcHandlers.put(method, handler);
        LOGGER.info("Registered RPC handler: " + method);
    }

    /**
     * Handles the 'list-tools' JSON-RPC method.
     * Subclasses should override to provide tool listing functionality.
     *
     * @param request  The JSON-RPC request
     * @param response The JSON-RPC response to populate
     */
    abstract void handleListTools(JsonRpcRequest request, JsonRpcResponse response);

    /**
     * Handles the 'call-tool' JSON-RPC method.
     * Subclasses should override to provide tool invocation functionality.
     *
     * @param request  The JSON-RPC request
     * @param response The JSON-RPC response to populate
     */
    abstract void handleCallTool(JsonRpcRequest request, JsonRpcResponse response);

    /**
     * Handles the 'list-resources' JSON-RPC method.
     * Subclasses should override to provide resource listing functionality.
     *
     * @param request  The JSON-RPC request
     * @param response The JSON-RPC response to populate
     */
    abstract void handleListResources(JsonRpcRequest request, JsonRpcResponse response);

    /**
     * Handles the 'read-resource' JSON-RPC method.
     * Subclasses should override to provide resource reading functionality.
     *
     * @param request  The JSON-RPC request
     * @param response The JSON-RPC response to populate
     */
    abstract void handleReadResource(JsonRpcRequest request, JsonRpcResponse response);

    /**
     * Handles the 'list-prompts' JSON-RPC method.
     * Subclasses should override to provide prompt listing functionality.
     *
     * @param request  The JSON-RPC request
     * @param response The JSON-RPC response to populate
     */
    abstract void handleListPrompts(JsonRpcRequest request, JsonRpcResponse response);

    /**
     * Handles the 'get-prompt' JSON-RPC method.
     * Subclasses should override to provide prompt retrieval functionality.
     *
     * @param request  The JSON-RPC request
     * @param response The JSON-RPC response to populate
     */
    abstract void handleGetPrompt(JsonRpcRequest request, JsonRpcResponse response);

    /**
     * Handles the 'logging/setLevel' JSON-RPC method.
     * Subclasses should override to provide logging set level functionality.
     *
     * @param request  The JSON-RPC request
     * @param response The JSON-RPC response to populate
     */
    abstract void handleLoggingSetLevel(JsonRpcRequest request, JsonRpcResponse response);

    /**
     * Gets the current session state based on the current session ID.
     *
     * @return The current state
     */
    protected SessionState getSessionState() {
        String sessionId = currentSessionId.get();
        if (sessionId != null) {
            return sessionStates.getOrDefault(sessionId, SessionState.DISCONNECTED);
        }
        return SessionState.DISCONNECTED;
    }

    /**
     * Sets the session state for the current session.
     *
     * @param state The new state
     */
    protected void setSessionState(SessionState state) {
        String sessionId = currentSessionId.get();
        if (sessionId != null) {
            sessionStates.put(sessionId, state);
        }
    }
}