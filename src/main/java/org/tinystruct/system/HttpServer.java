/*******************************************************************************
 * Copyright  (c) 2013, 2026 James M. ZHOU
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *    http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 *******************************************************************************/
package org.tinystruct.system;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import jakarta.activation.MimetypesFileTypeMap;
import org.tinystruct.AbstractApplication;
import org.tinystruct.ApplicationContext;
import org.tinystruct.ApplicationException;
import org.tinystruct.application.Container;
import org.tinystruct.application.Context;
import org.tinystruct.application.Variables;
import org.tinystruct.data.component.Builder;
import org.tinystruct.data.component.Struct;
import org.tinystruct.http.Reforward;
import org.tinystruct.http.*;

import org.tinystruct.system.annotation.Action;
import org.tinystruct.system.annotation.Argument;
import org.tinystruct.system.util.ServerExecutorFactory;
import io.jsonwebtoken.Claims;
import io.jsonwebtoken.Jws;
import io.jsonwebtoken.JwtException;
import io.jsonwebtoken.MalformedJwtException;
import org.tinystruct.http.security.JWTManager;
import org.tinystruct.http.security.TokenGuard;

import java.io.*;
import java.net.InetSocketAddress;
import java.nio.ByteBuffer;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.text.ParseException;
import java.text.SimpleDateFormat;
import java.util.*;
import java.util.concurrent.ExecutorService;
import java.util.logging.Level;
import java.util.logging.Logger;

import static org.tinystruct.http.Constants.HTTP_REQUEST;
import static org.tinystruct.http.Constants.HTTP_RESPONSE;
import static org.tinystruct.http.Constants.HTTP_HOST;

public class HttpServer extends AbstractApplication implements Bootstrap {
    private final Logger logger = Logger.getLogger(HttpServer.class.getName());
    private com.sun.net.httpserver.HttpServer server;
    private volatile boolean started = false;
    private ExecutorService executor;
    private Thread shutdownHook;
    private SessionListener sessionListener;
    private Settings settings;
    public static final String HTTP_DATE_FORMAT = "EEE, dd MMM yyyy HH:mm:ss zzz";
    public static final String HTTP_DATE_GMT_TIMEZONE = "GMT";
    public static final int HTTP_CACHE_SECONDS = 60;

    public HttpServer() {
    }

    @Override
    public void init() {
        this.setTemplateRequired(false);
    }

    @Action(value = "start", description = "Start an HTTP server.", options = {
            @Argument(key = "server-port", description = "Server port"),
            @Argument(key = "http.proxyHost", description = "Proxy host for http"),
            @Argument(key = "http.proxyPort", description = "Proxy port for http"),
            @Argument(key = "https.proxyHost", description = "Proxy host for https"),
            @Argument(key = "https.proxyPort", description = "Proxy port for https"),
            @Argument(key = "server-threads", description = "Number of server threads (default: 0 - uses system default)"),
            @Argument(key = "server-virtual-threads", description = "Enable virtual threads (Java 21+, default: false)"),
            @Argument(key = "open-browser", description = "Open browser automatically")
    }, example = "bin/dispatcher start --import org.tinystruct.system.HttpServer --server-port 8080", mode = Action.Mode.CLI)
    @Override
    public void start() throws ApplicationException {
        if (started) return;

        String charsetName = null;
        this.settings = new Settings();
        if (this.settings.get("default.file.encoding") != null)
            charsetName = settings.getOrDefault("default.file.encoding", Charset.defaultCharset().name());

        if (charsetName != null && !charsetName.trim().isEmpty())
            System.setProperty("file.encoding", charsetName);

        this.settings.set("language", "zh_CN");
        if (this.settings.get("system.directory") == null)
            this.settings.set("system.directory", System.getProperty("user.dir"));

        try {
            // Initialize the application manager with the configuration.
            ApplicationManager.init(this.settings);
        } catch (ApplicationException e) {
            logger.log(Level.SEVERE, e.getMessage(), e);
        }

        // The port that we should run on can be set into an environment variable
        // Look for that variable and default to 8080 if it isn't there.
        int webPort = 8080;
        int serverThreads = 0; // 0 means system default
        boolean openBrowser = Boolean.parseBoolean(this.settings.getOrDefault("default.server.open_browser", "true"));

        if (getContext() != null) {
            if (getContext().getAttribute("--http.proxyHost") != null && getContext().getAttribute("--http.proxyPort") != null) {
                System.setProperty("http.proxyHost", getContext().getAttribute("--http.proxyHost").toString());
                System.setProperty("http.proxyPort", getContext().getAttribute("--http.proxyPort").toString());
            }

            if (getContext().getAttribute("--https.proxyHost") != null && getContext().getAttribute("--https.proxyPort") != null) {
                System.setProperty("https.proxyHost", getContext().getAttribute("--https.proxyHost").toString());
                System.setProperty("https.proxyPort", getContext().getAttribute("--https.proxyPort").toString());
            }

            if (getContext().getAttribute("--server-port") != null) {
                webPort = Integer.parseInt(getContext().getAttribute("--server-port").toString());
            }

            if (getContext().getAttribute("--server-threads") != null) {
                serverThreads = Integer.parseInt(getContext().getAttribute("--server-threads").toString());
            }

            if (getContext().getAttribute("--server-virtual-threads") != null) {
                this.settings.set(ServerExecutorFactory.VIRTUAL_THREADS_KEY,
                        getContext().getAttribute("--server-virtual-threads").toString());
            }

            if (getContext().getAttribute("--open-browser") != null) {
                openBrowser = Boolean.parseBoolean(getContext().getAttribute("--open-browser").toString());
            }
        }

        System.out.println(ApplicationManager.call("--logo", null, Action.Mode.CLI));

        final long start = System.currentTimeMillis();

        try {
            // Create HTTP server
            server = com.sun.net.httpserver.HttpServer.create(new InetSocketAddress(webPort), 0);

            // Use virtual threads when server.virtual_threads=true on Java 21+, otherwise a bounded worker pool.
            this.executor = ServerExecutorFactory.createServerExecutor(
                    this.settings, serverThreads, "tinystruct-http-", true);
            server.setExecutor(this.executor);

            // Create context and set handler
            server.createContext("/", new DefaultHttpHandler(this.settings));

            // Configure context attributes similar to Tomcat setup
            initServerDefaults();

            // Start the server
            server.start();
            this.started = true;

            logger.info("HTTP server (" + webPort + ") startup in " + (System.currentTimeMillis() - start) + " ms");

            // Open the default browser
            if (openBrowser) {
                getContext().setAttribute("--url", "http://localhost:" + webPort);
                ApplicationManager.call("open", getContext(), Action.Mode.CLI);
            }

            // Keep the server running
            logger.info("Server is running. Press Ctrl+C to stop.");

            // Add shutdown hook (one per start; removed again in stop())
            this.shutdownHook = new Thread(() -> {
                logger.info("Shutting down HTTP server...");
                stop();
                SSEPushManager.shutdownIfInitialized();
            });
            Runtime.getRuntime().addShutdownHook(this.shutdownHook);

            // Drop the per-session application clones when a session ends.
            this.sessionListener = event -> {
                if (event.getType() == SessionEvent.Type.DESTROYED && event.getSession() != null) {
                    Container.getInstance().removeContext(event.getSession().getId());
                }
            };
            SessionManager.getInstance().addListener(this.sessionListener);

            // Keep the main thread alive
            while (started) {
                try {
                    Thread.sleep(1000);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }

        } catch (IOException e) {
            throw new ApplicationException("Failed to start HTTP server: " + e.getMessage(), e);
        }
    }

    private void initServerDefaults() {
        // Initialize default server settings
        logger.info("Initializing HTTP server defaults");

        // Set system properties for server configuration
        System.setProperty("sun.net.httpserver.nodelay", "true");

        // Additional server configuration can be added here
    }

    @Override
    public void stop() {
        if (server != null && started) {
            logger.info("Stopping HTTP server...");
            server.stop(2); // Wait up to 2 seconds for existing connections to finish
            started = false;

            if (executor != null) {
                ServerExecutorFactory.shutdownQuietly(executor, 2);
                executor = null;
            }

            // Long-lived SSE streams hold their own threads; close them with the server.
            SSEPushManager.closeAllIfInitialized();

            if (sessionListener != null) {
                SessionManager.getInstance().removeListener(sessionListener);
                sessionListener = null;
            }

            if (shutdownHook != null && Thread.currentThread() != shutdownHook) {
                try {
                    Runtime.getRuntime().removeShutdownHook(shutdownHook);
                } catch (IllegalStateException ignored) {
                    // JVM is already shutting down.
                }
            }
            shutdownHook = null;
            logger.info("HTTP server stopped");
        }
    }

    @Action(value = "error", description = "Error page")
    public Object exceptionCaught() throws ApplicationException {
        Request<?, ?> request = (Request<?, ?>) getContext().getAttribute(HTTP_REQUEST);
        Response<?, ?> response = (Response<?, ?>) getContext().getAttribute(HTTP_RESPONSE);

        Reforward reforward = new Reforward(request, response);
        this.setVariable("from", reforward.getFromURL());

        Session session = request.getSession();
        if (session.getAttribute("error") != null) {
            ApplicationException exception = (ApplicationException) session.getAttribute("error");

            String message = exception.getRootCause().getMessage();
            this.setVariable("exception.message", Objects.requireNonNullElse(message, "Unknown error"));

            StackTraceElement[] stackTrace = exception.getStackTrace();
            StringBuilder builder = new StringBuilder();
            builder.append(exception).append("\n");
            for (StackTraceElement stackTraceElement : stackTrace) {
                builder.append(stackTraceElement.toString()).append("\n");
            }
            logger.severe(builder.toString());

            return this.getVariable("exception.message").getValue().toString();
        } else {
            reforward.forward();
        }

        return "This request is forbidden!";
    }

    /**
     * HTTP handler that integrates with tinystruct framework
     */
    private class DefaultHttpHandler implements HttpHandler {

        private final Settings settings;
        private volatile boolean staticDirWarned = false;
        private volatile boolean corsMisconfigWarned = false;

        private DefaultHttpHandler(Settings settings) {
            this.settings = settings;
        }

        @Override
        public void handle(HttpExchange exchange) throws IOException {
            // Worker threads are reused across users, so request-scoped template variables must
            // never survive a request (or be inherited from a previous one).
            Variables.clear();
            try {
                doHandle(exchange);
            } finally {
                Variables.clear();
            }
        }

        private void doHandle(HttpExchange exchange) throws IOException {
            try {
                String origin = exchange.getRequestHeaders().getFirst("Origin");
                boolean allowCredentials = "true".equalsIgnoreCase(settings.get("cors.allow.credentials"));
                String allowOrigin = getAllowOrigin(origin, allowCredentials);
                if (allowOrigin != null) {
                    exchange.getResponseHeaders().set("Access-Control-Allow-Origin", allowOrigin);
                    if (!"*".equals(allowOrigin)) {
                        exchange.getResponseHeaders().set("Vary", "Origin");
                    }
                    if (allowCredentials) {
                        exchange.getResponseHeaders().set("Access-Control-Allow-Credentials", "true");
                    }
                }

                // Expose specific response headers for clients to read (configure via cors.exposed.headers)
                String exposeHeaders = settings.getOrDefault("cors.exposed.headers", "");
                if (!exposeHeaders.isEmpty()) {
                    exchange.getResponseHeaders().set("Access-Control-Expose-Headers", exposeHeaders);
                }

                // Handle CORS preflight (OPTIONS) requests up-front: these have no body.
                if ("OPTIONS".equalsIgnoreCase(exchange.getRequestMethod())) {
                    String configuredMethods = settings.get("cors.allowed.methods");
                    String allowMethods = (configuredMethods != null && !configuredMethods.trim().isEmpty())
                            ? configuredMethods
                            : "GET,POST,PUT,DELETE,OPTIONS,PATCH";
                    exchange.getResponseHeaders().set("Access-Control-Allow-Methods", allowMethods);

                    String configuredHeaders = settings.get("cors.allowed.headers");
                    String allowHeaders = (configuredHeaders != null && !configuredHeaders.trim().isEmpty())
                            ? configuredHeaders
                            : "Content-Type,Authorization,Mcp-Session-Id,Mcp-Conversation-Id";
                    exchange.getResponseHeaders().set("Access-Control-Allow-Headers", allowHeaders);

                    // Cache the preflight response for a configurable duration (seconds)
                    String configuredMaxAge = settings.get("cors.preflight.maxage");
                    String maxAge = (configuredMaxAge != null && !configuredMaxAge.trim().isEmpty())
                            ? configuredMaxAge
                            : "3600";
                    exchange.getResponseHeaders().set("Access-Control-Max-Age", maxAge);

                    // No response body for preflight; return 204 No Content
                    exchange.sendResponseHeaders(204, -1);
                    try {
                        exchange.close();
                    } catch (Exception ignore) {
                    }
                    return;
                }

                // Enforce server name restriction if configured
                String configuredServerName = settings.get("server.name");
                if (configuredServerName != null && !configuredServerName.trim().isEmpty()) {
                    String hostHeader = exchange.getRequestHeaders().getFirst("Host");
                    boolean hostAllowed = false;
                    if (hostHeader != null) {
                        for (String allowed : configuredServerName.split(",")) {
                            if (hostHeader.equalsIgnoreCase(allowed.trim())) {
                                hostAllowed = true;
                                break;
                            }
                        }
                    }
                    if (!hostAllowed) {
                        logger.warning("Rejected request: Host header '" + hostHeader + "' does not match any configured server.name '" + configuredServerName.trim() + "'");
                        sendErrorResponse(exchange, 400, "Bad Request: Invalid server name.");
                        return;
                    }
                }

                // Serve static files first (mirror Netty's HttpStaticFileHandler precedence)
                if ("GET".equalsIgnoreCase(exchange.getRequestMethod())) {
                    if (tryServeStatic(exchange)) {
                        return;
                    }
                }

                // Enforce the body-size limit: reject a declared oversize body up front, and cap
                // the stream so chunked bodies without a Content-Length are bounded too.
                long maxContentLength = maxContentLength();
                String declaredLength = exchange.getRequestHeaders().getFirst(Header.CONTENT_LENGTH.name());
                if (declaredLength != null) {
                    long declared;
                    try {
                        declared = Long.parseLong(declaredLength.trim());
                    } catch (NumberFormatException e) {
                        sendErrorResponse(exchange, 400, "Bad Request: invalid Content-Length.");
                        return;
                    }
                    if (declared > maxContentLength) {
                        sendErrorResponse(exchange, 413, "Request body too large.");
                        return;
                    }
                }
                exchange.setStreams(new LimitedInputStream(exchange.getRequestBody(), maxContentLength), null);

                // Create tinystruct Request and Response wrappers
                ServerRequest request = new ServerRequest(exchange);
                ServerResponse response = new ServerResponse(exchange);

                // Set up context
                ApplicationContext context = new ApplicationContext();

                // Authenticate request
                ResponseStatus authStatus = authenticateRequest(request, context);
                if (authStatus != ResponseStatus.OK) {
                    sendErrorResponse(exchange, authStatus.code(), authStatus == ResponseStatus.UNAUTHORIZED ? "Invalid or expired token." : authStatus.toString());
                    return;
                }
                // Set up session ID first
                context.setId(request.getSession().getId());
                context.setAttribute(HTTP_REQUEST, request);
                context.setAttribute(HTTP_RESPONSE, response);

                // Process SSE first to ensure correct headers and long-lived connection
                if (isSSE(exchange)) {
                    handleSSE(request, response, context);
                    return;
                }

                // Process the request using tinystruct's DefaultHandler logic
                processRequest(request, response, context);
            } catch (ApplicationException e) {
                if (isTooLarge(e)) {
                    sendErrorResponse(exchange, 413, "Request body too large.");
                    return;
                }
                logger.log(Level.SEVERE, e.getMessage(), e);
                // If it's a closed stream exception, we shouldn't attempt to write an error back.
                if (e.getCause() instanceof IOException && e.getCause().getClass().getName().contains("StreamClosedException")) {
                    return;
                }

                int status = e.getStatus();
                ResponseStatus responseStatus = ResponseStatus.valueOf(status);
                if (responseStatus == null)
                    responseStatus = ResponseStatus.INTERNAL_SERVER_ERROR;

                try {
                    sendErrorResponse(exchange, responseStatus.code(), clientMessage(e, responseStatus.code()));
                } catch (Exception ignored) {
                }
            } catch (Exception e) {
                if (isTooLarge(e)) {
                    sendErrorResponse(exchange, 413, "Request body too large.");
                    return;
                }
                logger.log(Level.SEVERE, e.getMessage(), e);
                // If it's a closed stream exception, we shouldn't attempt to write an error back.
                if (e instanceof IOException && e.getClass().getName().contains("StreamClosedException")) {
                    return;
                }
                if (e.getCause() instanceof IOException && e.getCause().getClass().getName().contains("StreamClosedException")) {
                    return;
                }

                String environment = settings.getOrDefault("system.environment", "production");
                String errorMessage = "development".equalsIgnoreCase(environment) ? 
                        "Internal Server Error" + (e.getMessage() != null ? ": " + e.getMessage() : "") : 
                        "Internal Server Error";
                // Try to send error only if headers haven't been committed yet
                sendErrorResponse(exchange, 500, errorMessage);
            }
        }

        /**
         * Text sent to the client for an error. 4xx messages describe the client's mistake and are
         * kept. 5xx messages can carry internal details (SQL, class names), so outside
         * {@code system.environment=development} they are replaced with a generic text; the full
         * error is still logged.
         */
        private String clientMessage(ApplicationException e, int status) {
            String environment = settings.getOrDefault("system.environment", "production");
            if (status >= 500 && !"development".equalsIgnoreCase(environment)) {
                return "Internal Server Error";
            }
            return e.getMessage() != null ? e.getMessage() : "Error in request processing";
        }

        private long maxContentLength() {
            try {
                return Long.parseLong(settings.getOrDefault("default.http.max_content_length", "4194304").trim());
            } catch (NumberFormatException e) {
                return 4194304L;
            }
        }

        private boolean isTooLarge(Throwable t) {
            for (int depth = 0; t != null && depth < 10; depth++, t = t.getCause()) {
                if (t instanceof RequestTooLargeException) {
                    return true;
                }
            }
            return false;
        }

        private String getAllowOrigin(String origin, boolean allowCredentials) {
            String allowedOrigins = settings.get("cors.allowed.origins");
            boolean unconfiguredOrWildcard = allowedOrigins == null
                    || allowedOrigins.trim().isEmpty()
                    || "*".equals(allowedOrigins.trim());

            if (allowCredentials) {
                // Credentialed CORS requires an explicit allowlist; never reflect arbitrary origins.
                if (unconfiguredOrWildcard) {
                    if (!corsMisconfigWarned) {
                        corsMisconfigWarned = true;
                        logger.warning("CORS misconfiguration: cors.allow.credentials=true requires an explicit "
                                + "cors.allowed.origins allowlist (not empty or '*'). Omitting CORS headers.");
                    }
                    return null;
                }
                if (origin == null || origin.isEmpty()) {
                    return null;
                }
                for (String allowed : allowedOrigins.split(",")) {
                    String trimmed = allowed.trim();
                    if (!trimmed.isEmpty() && !"*".equals(trimmed) && origin.equalsIgnoreCase(trimmed)) {
                        return origin;
                    }
                }
                return null;
            }

            if (unconfiguredOrWildcard) {
                return "*";
            }

            if (origin != null && !origin.isEmpty()) {
                for (String allowed : allowedOrigins.split(",")) {
                    String trimmed = allowed.trim();
                    if ("*".equals(trimmed)) {
                        return "*";
                    }
                    if (!trimmed.isEmpty() && origin.equalsIgnoreCase(trimmed)) {
                        return origin;
                    }
                }
            }

            return null;
        }

        private ResponseStatus authenticateRequest(Request<?, ?> request, Context context) {
            Object authorization;
            if ((authorization = request.headers().get(Header.AUTHORIZATION)) != null) {
                String authHeader = authorization.toString();
                if (authHeader != null && authHeader.startsWith("Bearer ")) {
                    String token = authHeader.substring(7);

                    JWTManager jwtManager = new JWTManager();
                    jwtManager.withTokenGuard(new TokenGuard(this.settings));
                    String publicKey = settings.get("jwt.key.public");
                    String secret = settings.get("jwt.secret");

                    if (publicKey != null && !publicKey.trim().isEmpty()) {
                        jwtManager.withPublicKey(publicKey);
                    } else if (secret != null && !secret.trim().isEmpty()) {
                        String secretFormat = settings.get("jwt.secret.format");
                        if (secretFormat != null && secretFormat.equalsIgnoreCase("plain")) {
                            jwtManager.withSecret(secret);
                        } else {
                            jwtManager.withBase64Secret(secret);
                        }
                    } else {
                        // Log a warning and reject the request to avoid using a weak/empty key.
                        logger.warning("Neither jwt.key.public nor jwt.secret is configured. " +
                                "Bearer token authentication is disabled. " +
                                "Please set jwt.secret (>= 256-bit) or jwt.key.public in application.properties.");
                        return ResponseStatus.UNAUTHORIZED;
                    }

                    String clockSkewSeconds = settings.get("jwt.clock.skew.seconds");
                    if (clockSkewSeconds != null && !clockSkewSeconds.trim().isEmpty()) {
                        try {
                            jwtManager.withClockSkewSeconds(Long.parseLong(clockSkewSeconds.trim()));
                        } catch (IllegalArgumentException e) {
                            logger.warning("Invalid jwt.clock.skew.seconds value: " + clockSkewSeconds);
                        }
                    }

                    String timezone = settings.get("jwt.timezone");
                    if (timezone != null && !timezone.trim().isEmpty()) {
                        try {
                            jwtManager.withTimezone(timezone);
                        } catch (java.time.DateTimeException | IllegalArgumentException e) {
                            logger.warning("Invalid jwt.timezone value: " + timezone);
                        }
                    }

                    try {
                        Jws<Claims> claims = jwtManager.parseToken(token);
                        context.setAttribute("CLAIMS", claims);
                        return ResponseStatus.OK;
                    } catch (JWTManager.BlockedTokenException e) {
                        logger.warning("Token blocked: " + e.getMessage());
                        return ResponseStatus.FORBIDDEN;
                    } catch (MalformedJwtException | IllegalArgumentException e) {
                        logger.warning("JWT validation failed: " + e.getMessage());
                        return ResponseStatus.BAD_REQUEST;
                    } catch (JwtException e) {
                        // Log authentication failure
                        logger.warning("JWT validation failed: " + e.getMessage());
                        return ResponseStatus.UNAUTHORIZED;
                    }
                }
            }
            return ResponseStatus.OK; // Allow requests without a token
        }

        private boolean isSSE(HttpExchange exchange) {
            String accept = exchange.getRequestHeaders().getFirst("Accept");
            return accept != null && accept.contains("text/event-stream");
        }

        private void handleSSE(ServerRequest request, ServerResponse response, Context context) throws IOException, ApplicationException {
            String query = request.getParameter("q");
            if ((query == null || query.isEmpty())
                    && "enabled".equalsIgnoreCase(this.settings.get("default.url_rewrite"))) {
                String path = request.getPath();
                if (path != null && path.length() > 1) {
                    query = path.substring(1);
                }
            }
            if (query != null && !query.isEmpty()) {
                Method method = request.method();
                Action.Mode mode = Action.Mode.fromName(method.name());
                Object call = ApplicationManager.call(query, context, mode);
                if (!response.isClosed()) {
                    // If the SSE action rejected the request (e.g. 401 Unauthorized), send the error
                    // response immediately instead of opening an SSE stream or registering a client.
                    if (response.status() != null && response.status() != ResponseStatus.OK) {
                        response.addHeader(Header.CONTENT_TYPE.name(), "application/json; charset=UTF-8");
                        byte[] errBytes = call != null ? String.valueOf(call).getBytes(StandardCharsets.UTF_8) : new byte[0];
                        response.writeAndFlush(errBytes);
                        response.close();
                        return;
                    }

                    String sessionId = context.getId();
                    // Let the action handler inject a specific push manager via context (e.g. MCPPushManager);
                    // fall back to the generic SSEPushManager if none was specified.
                    Object pmAttr = context.getAttribute("sse.push.manager");
                    SSEPushManager pushManager = (pmAttr instanceof SSEPushManager)
                            ? (SSEPushManager) pmAttr
                            : SSEPushManager.getInstance();

                    // Refuse before any SSE header is sent: once the 200 stream is open, a client
                    // the manager will not register can no longer be told why.
                    if (!pushManager.canRegister(sessionId)) {
                        response.setStatus(ResponseStatus.SERVICE_UNAVAILABLE);
                        response.addHeader(Header.CONTENT_TYPE.name(), "application/json; charset=UTF-8");
                        response.writeAndFlush("{\"error\":\"Too many SSE clients\"}".getBytes(StandardCharsets.UTF_8));
                        response.close();
                        return;
                    }

                    // Set SSE headers only after the action succeeds
                    String charsetName = settings.getOrDefault("default.file.encoding", Charset.defaultCharset().name());
                    response.addHeader(Header.CONTENT_TYPE.name(), "text/event-stream; charset=" + charsetName);
                    response.addHeader(Header.CACHE_CONTROL.name(), "no-cache");
                    response.addHeader(Header.CONNECTION.name(), "keep-alive");
                    response.addHeader(Header.TRANSFER_ENCODING.name(), "chunked");
                    response.addHeader("X-Accel-Buffering", "no");

                    response.setStatus(ResponseStatus.OK);
                    // Ensure chunked streaming for SSE before any write
                    response.sendHeaders(-1);
                    Object registration = pushManager.register(sessionId, response);

                    if (call instanceof Builder) {
                        pushManager.push(sessionId, (Builder) call);
                    } else if (call instanceof String) {
                        Builder builder = new Builder();
                        builder.parse((String) call);
                        pushManager.push(sessionId, builder);
                    }

                    if (registration instanceof SSEClient) {
                        // The SSEClient runs on its own thread (submitted to SSEPushManager's executor).
                        // The handler thread must NOT block here — doing so would hold a thread-pool
                        // thread for the entire SSE session lifetime, exhausting the pool under load.
                        // Cleanup (close + remove) is handled by the SSEClient thread itself when the
                        // connection ends or the heartbeat detects a broken pipe inside SSEClient.run().
                    } else if (registration == null) {
                        if (request.method() != Method.GET) {
                            response.writeAndFlush(String.valueOf(call).getBytes(StandardCharsets.UTF_8));
                        }
                        // Not registered (limit reached in a race, shutdown, or a stream already
                        // open for this session): nothing will ever write to this exchange, so
                        // close it instead of leaving the client waiting.
                        response.close();
                    }
                }
            } else {
                sendErrorResponse(response.get(), 400, "Bad Request: missing SSE endpoint.");
            }
        }

        private boolean tryServeStatic(HttpExchange exchange) {
            try {
                // getPath() is already percent-decoded (and, unlike URLDecoder, keeps '+' intact)
                String uri = exchange.getRequestURI().getPath();
                if (uri == null || uri.isEmpty() || uri.equals("/")) {
                    return false;
                }

                if ("/favicon.ico".equals(uri)) {
                    Path resolvedFavicon = sanitizeUri(uri);
                    if (resolvedFavicon != null && Files.isRegularFile(resolvedFavicon)) {
                        File file = resolvedFavicon.toFile();
                        return sendStaticFile(exchange, file);
                    }
                    try (InputStream stream = getClass().getResourceAsStream("/favicon.ico")) {
                        if (stream != null) {
                            byte[] bytes = stream.readAllBytes();
                            exchange.getResponseHeaders().set("Content-Type", "image/x-icon");
                            exchange.sendResponseHeaders(200, bytes.length);
                            try (OutputStream os = exchange.getResponseBody()) {
                                os.write(bytes);
                            }
                            exchange.close();
                            return true;
                        }
                    } catch (Exception ignore) {
                    }
                    return false;
                }

                // Reject path traversal, illegal characters, and hidden files with 403 Forbidden
                if (isForbiddenPath(uri)) {
                    logger.warning("Rejected forbidden file access attempt: " + uri);
                    sendErrorResponse(exchange, 403, "This request is forbidden!");
                    return true;
                }

                // Attempt to serve regular file from the configured static directory
                Path resolved = sanitizeUri(uri);
                if (resolved != null && Files.isRegularFile(resolved)) {
                    return sendStaticFile(exchange, resolved.toFile());
                }

                // Forbid any direct download of files that exist in the project root directory
                if (isProjectRootFile(uri)) {
                    logger.warning("Rejected attempt to download project root file: " + uri);
                    sendErrorResponse(exchange, 403, "This request is forbidden!");
                    return true;
                }

                return false;
            } catch (Exception e) {
                logger.log(Level.FINE, "Static serve miss: " + e.getMessage(), e);
                return false;
            }
        }

        private boolean sendStaticFile(HttpExchange exchange, File file) throws IOException, ParseException {
            // If-Modified-Since support
            String ifModifiedSince = exchange.getRequestHeaders().getFirst("If-Modified-Since");
            if (ifModifiedSince != null && !ifModifiedSince.isEmpty()) {
                SimpleDateFormat df = new SimpleDateFormat(HTTP_DATE_FORMAT, Locale.US);
                df.setTimeZone(TimeZone.getTimeZone(HTTP_DATE_GMT_TIMEZONE));
                Date ims = df.parse(ifModifiedSince);
                long imsSeconds = ims.getTime() / 1000;
                long fileSeconds = file.lastModified() / 1000;
                if (imsSeconds == fileSeconds) {
                    // 304 Not Modified
                    setDateHeader(exchange);
                    exchange.sendResponseHeaders(304, -1);
                    exchange.close();
                    return true;
                }
            }

            // Content-Type
            String contentType = null;
            try {
                MimetypesFileTypeMap mimeTypesMap = new MimetypesFileTypeMap(HttpServer.class.getResourceAsStream("/META-INF/mime.types"));
                contentType = mimeTypesMap.getContentType(file);
            } catch (Exception ignore) {
            }
            if (contentType == null || contentType.equalsIgnoreCase("application/octet-stream")) {
                try {
                    contentType = Files.probeContentType(Path.of(file.getName()));
                } catch (IOException ignore) {
                }
            }
            if (contentType == null) contentType = "application/octet-stream";

            // Cache headers
            setDateAndCacheHeaders(exchange, file);
            exchange.getResponseHeaders().set("Content-Type", contentType);

            long length = file.length();
            exchange.sendResponseHeaders(200, length);
            try (InputStream in = new FileInputStream(file); OutputStream os = exchange.getResponseBody()) {
                in.transferTo(os);
            }
            exchange.close();
            return true;
        }

        private boolean isForbiddenPath(String decoded) {
            if (decoded == null || decoded.isEmpty() || decoded.length() > 2048) {
                return true;
            }
            if (decoded.indexOf('\0') >= 0) {
                return true;
            }
            String relative = decoded.startsWith("/") ? decoded.substring(1) : decoded;
            relative = relative.replace('\\', '/');
            for (String segment : relative.split("/")) {
                if (segment.equals("..") || segment.equals(".")) {
                    return true;
                }
            }
            return false;
        }

        private boolean isProjectRootFile(String decoded) {
            if (decoded == null || decoded.isEmpty()) return false;
            String relative = decoded.startsWith("/") ? decoded.substring(1) : decoded;
            relative = relative.replace('\\', '/');
            if (relative.isEmpty() || relative.indexOf(':') >= 0 || relative.indexOf('\0') >= 0) return false;
            Path workDir = Paths.get(System.getProperty("user.dir")).toAbsolutePath().normalize();
            try {
                Path candidate = workDir.resolve(relative).normalize();
                if (candidate.startsWith(workDir) && !candidate.equals(workDir)) {
                    return Files.isRegularFile(candidate);
                }
            } catch (java.nio.file.InvalidPathException ignored) {
            }
            return false;
        }

        private Path sanitizeUri(String decoded) {
            if (decoded == null || decoded.isEmpty() || decoded.charAt(0) != '/' || decoded.length() > 2048) {
                return null;
            }
            String relative = decoded.substring(1).replace('\\', '/');
            // ':' covers drive letters and NTFS alternate data streams (file::$DATA)
            if (relative.isEmpty() || relative.indexOf('\0') >= 0 || relative.indexOf(':') >= 0) {
                return null;
            }
            Path workDir = Paths.get(System.getProperty("user.dir")).toAbsolutePath().normalize();
            String staticDirConfig = settings.get("server.static.dirs");
            if (staticDirConfig == null || staticDirConfig.trim().isEmpty()) {
                staticDirConfig = settings.getOrDefault("server.static.dir", "static");
            }
            String[] dirs = staticDirConfig.split("[,;]");
            for (String dir : dirs) {
                dir = dir.trim();
                if (dir.isEmpty()) continue;
                Path baseDir = workDir.resolve(dir).toAbsolutePath().normalize();
                if (workDir.startsWith(baseDir)) {
                    if (!staticDirWarned) {
                        staticDirWarned = true;
                        logger.warning("server.static.dir must be a sub-directory of the working directory; static file serving is disabled for: " + dir);
                    }
                    continue;
                }
                for (Path root : new Path[]{baseDir, Paths.get(System.getProperty("user.dir")).toAbsolutePath().normalize()}) {
                    Path requested;
                    try {
                        requested = root.resolve(relative).normalize();
                    } catch (java.nio.file.InvalidPathException e) {
                        continue;
                    }
                    if (!requested.startsWith(baseDir) || requested.equals(baseDir)) {
                        continue;
                    }
                    boolean invalid = false;
                    for (Path part : baseDir.relativize(requested)) {
                        String name = part.toString();
                        // Never serve hidden files or folders (.git, .env, ...), and reject Windows
                        // trailing dot/space aliases ("secret.txt." resolves to "secret.txt").
                        if (name.startsWith(".") || name.endsWith(".") || name.endsWith(" ")) {
                            invalid = true;
                            break;
                        }
                    }
                    if (invalid) {
                        continue;
                    }
                    // Resolve symlinks so a link inside the directory cannot point outside of it
                    try {
                        if (Files.isRegularFile(requested) && requested.toRealPath().startsWith(baseDir.toRealPath())) {
                            return requested;
                        }
                    } catch (IOException ignored) {
                    }
                }
            }
            return null;
        }

        private void setDateHeader(HttpExchange exchange) {
            SimpleDateFormat df = new SimpleDateFormat(HTTP_DATE_FORMAT, Locale.US);
            df.setTimeZone(TimeZone.getTimeZone(HTTP_DATE_GMT_TIMEZONE));
            Calendar time = new GregorianCalendar();
            exchange.getResponseHeaders().set("Date", df.format(time.getTime()));
        }

        private void setDateAndCacheHeaders(HttpExchange exchange, File file) {
            SimpleDateFormat df = new SimpleDateFormat(HTTP_DATE_FORMAT, Locale.US);
            df.setTimeZone(TimeZone.getTimeZone(HTTP_DATE_GMT_TIMEZONE));
            Calendar time = new GregorianCalendar();
            exchange.getResponseHeaders().set("Date", df.format(time.getTime()));
            time.add(Calendar.SECOND, HTTP_CACHE_SECONDS);
            exchange.getResponseHeaders().set("Expires", df.format(time.getTime()));
            exchange.getResponseHeaders().set("Cache-Control", "private, max-age=" + HTTP_CACHE_SECONDS);
            exchange.getResponseHeaders().set("Last-Modified", df.format(new Date(file.lastModified())));
        }

        private void processRequest(ServerRequest request, ServerResponse response, Context context) throws IOException, ApplicationException {
            try {
                // Handle command line parameters first (like HttpRequestHandler)
                String[] parameterNames = request.parameterNames();
                for (String parameter : parameterNames) {
                    if (parameter.startsWith("--")) {
                        context.setAttribute(parameter, request.getParameter(parameter));
                    }
                }

                // Handle language parameter
                String lang = request.getParameter("lang");
                if (lang != null && !lang.trim().isEmpty()) {
                    String name = lang.replace('-', '_');
                    if (Language.support(name) && !lang.equalsIgnoreCase(this.settings.get("language"))) {
                        context.setAttribute(LANGUAGE, name);
                    }
                }

                // Set up URL prefix logic (like HttpRequestHandler)
                String url_prefix = "/";
                if (this.settings.get("default.url_rewrite") != null && !"enabled".equalsIgnoreCase(this.settings.get("default.url_rewrite"))) {
                    url_prefix = "/?q=";
                }

                // Handle hostname configuration (like HttpRequestHandler)
                String host = String.valueOf(request.headers().get(Header.HOST));
                // The Host header is client-controlled and ends up in generated links, so accept
                // only a plain host[:port] value; anything else falls back to localhost.
                if (!host.matches("[A-Za-z0-9.\\-]+(:\\d{1,5})?|\\[[0-9A-Fa-f:.]+](:\\d{1,5})?")) {
                    host = "localhost";
                }
                String hostName;
                if ((hostName = this.settings.get("default.hostname")) != null) {
                    if (hostName.length() <= 3) {
                        hostName = host;
                    }
                } else {
                    hostName = host;
                }

                // Set up protocol (like HttpRequestHandler)
                String http_protocol = "http://";
                if (request.isSecure()) {
                    http_protocol = "https://";
                }

                // Set up context attributes (like HttpRequestHandler)
                context.setAttribute(HTTP_HOST, http_protocol + hostName + url_prefix);
                context.setAttribute(HTTP_REQUEST, request);
                context.setAttribute(HTTP_RESPONSE, response);

                // Ensure session cookie (JSESSIONID) is set like other servers
                // The cookie counts only if it carries the id the server is actually using. A
                // client-supplied id that was rejected (malformed or unknown) is replaced.
                boolean sessionCookieExists = false;
                for (Cookie cookie : request.cookies()) {
                    if (cookie.name().equalsIgnoreCase(Constants.JSESSIONID)
                            && context.getId() != null && context.getId().equals(cookie.value())) {
                        sessionCookieExists = true;
                        break;
                    }
                }
                if (!sessionCookieExists) {
                    Cookie cookie = new CookieImpl(Constants.JSESSIONID);
                    cookie.setValue(context.getId());
                    cookie.setHttpOnly(true);
                    if (request.isSecure()) {
                        cookie.setSecure(true);
                    }
                    cookie.setPath("/");
                    cookie.setMaxAge(-1);
                    response.addHeader(Header.SET_COOKIE.name(), cookie);
                }

                // Handle query using request.query() method (like HttpRequestHandler)
                String query = request.getParameter("q");
                // With clean URLs enabled, /user/42 routes like /?q=user/42 when no q is given.
                if ((query == null || query.isEmpty())
                        && "enabled".equalsIgnoreCase(this.settings.get("default.url_rewrite"))) {
                    String path = request.getPath();
                    if (path != null && path.length() > 1) {
                        query = path.substring(1);
                    }
                }
                if (query != null && query.length() > 1) {
                    Method method = request.method();
                    Action.Mode mode = Action.Mode.fromName(method.name());
                    handleRequest(query, context, response, mode);
                } else {
                    handleDefaultPage(context, response);
                }
            } catch (ApplicationException e) {
                logger.log(Level.SEVERE, "Error in request processing", e);
                // If it's a closed stream exception, we shouldn't attempt to write an error back.
                if (e.getCause() instanceof IOException && e.getCause().getClass().getName().contains("StreamClosedException")) {
                    return;
                }

                if (!response.isClosed()) {
                    try {
                        response.setContentType("text/plain; charset=UTF-8");
                        int status = e.getStatus();
                        ResponseStatus responseStatus = ResponseStatus.valueOf(status);
                        if (responseStatus == null)
                            responseStatus = ResponseStatus.INTERNAL_SERVER_ERROR;

                        response.setStatus(responseStatus);
                        response.writeAndFlush(clientMessage(e, responseStatus.code()).getBytes(StandardCharsets.UTF_8));
                        response.close();
                    } catch (Exception ignored) {
                        // If we can't send an error (headers/body already sent or stream closed), just ignore.
                    }
                }
            }
        }

        /**
         * Handles the HTTP request by processing the query.
         *
         * @param query    The query string
         * @param context  The application context
         * @param response The HTTP response object
         * @throws IOException if an I/O error occurs
         */
        private void handleRequest(String query, Context context, ServerResponse response, Action.Mode mode) throws IOException, ApplicationException {
            // Handle request
            Object message = ApplicationManager.call(query, context, mode);

            if (!response.isClosed()) {
                // Keep a Content-Type the action set; otherwise default to HTML.
                boolean typeSet = response.get().getResponseHeaders().containsKey(Header.CONTENT_TYPE.name());
                String contentType = "text/html; charset=UTF-8";
                try {
                    if (message instanceof ByteBuffer) {
                        if (!typeSet) response.setContentType("application/octet-stream");
                        response.setStatus(ResponseStatus.OK);
                        response.writeAndFlush((ByteBuffer) message);
                    } else if (message instanceof Struct struct) {
                        // A Builder/Builders result: the action stays dual-mode (the CLI prints
                        // toString()); here its UTF-8 bytes are written without an interim String.
                        if (!typeSet) response.setContentType(contentType);
                        response.setStatus(ResponseStatus.OK);
                        response.writeAndFlush(struct.toByteBuffer());
                    } else {
                        byte[] bytes;
                        if (message != null) {
                            if (message instanceof byte[]) {
                                if (!typeSet) response.setContentType("application/octet-stream");
                                bytes = (byte[]) message;
                            } else {
                                if (!typeSet) response.setContentType(contentType);
                                bytes = String.valueOf(message).getBytes(StandardCharsets.UTF_8);
                            }
                        } else {
                            if (!typeSet) response.setContentType(contentType);
                            bytes = "No response retrieved!".getBytes(StandardCharsets.UTF_8);
                        }

                        response.setStatus(ResponseStatus.OK);
                        response.writeAndFlush(bytes);
                    }
                } catch (Exception e) {
                    throw new ApplicationException(e.getMessage(), e);
                } finally {
                    response.close();
                }
            }
        }

        /**
         * Handles the default page request.
         *
         * @param context  The application context
         * @param response The HTTP response object
         * @throws IOException if an I/O error occurs
         */
        private void handleDefaultPage(Context context, ServerResponse response) throws ApplicationException {
            Object result = ApplicationManager.call(settings.getOrDefault("default.home.page", "say/Praise the Lord."), context, Action.Mode.HTTP_GET);
            if (!response.isClosed()) {
                try {
                    boolean typeSet = response.get().getResponseHeaders().containsKey(Header.CONTENT_TYPE.name());
                    if (result instanceof ByteBuffer) {
                        if (!typeSet) response.setContentType("application/octet-stream");
                        response.setStatus(ResponseStatus.OK);
                        response.writeAndFlush((ByteBuffer) result);
                    } else if (result instanceof byte[]) {
                        if (!typeSet) response.setContentType("application/octet-stream");
                        response.setStatus(ResponseStatus.OK);
                        response.writeAndFlush((byte[]) result);
                    } else if (result instanceof Struct struct) {
                        if (!typeSet) response.setContentType("text/html; charset=UTF-8");
                        response.setStatus(ResponseStatus.OK);
                        response.writeAndFlush(struct.toByteBuffer());
                    } else {
                        if (!typeSet) {
                            response.setContentType("text/html; charset=UTF-8");
                        }
                        byte[] bytes = String.valueOf(result).getBytes(StandardCharsets.UTF_8);
                        response.setStatus(ResponseStatus.OK);
                        response.writeAndFlush(bytes);
                    }
                } catch (Exception e) {
                    throw new ApplicationException(e.getMessage(), e);
                } finally {
                    response.close();
                }
            }
        }

        private void sendErrorResponse(HttpExchange exchange, int statusCode, String message) {
            try {
                byte[] responseBytes = (message != null ? message : "Unknown error").getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "text/plain; charset=UTF-8");
                exchange.sendResponseHeaders(statusCode, responseBytes.length);
                try (OutputStream os = exchange.getResponseBody()) {
                    os.write(responseBytes);
                    os.flush();
                }
            } catch (IOException e) {
                if ("headers already sent".equalsIgnoreCase(e.getMessage())) {
                    logger.log(Level.FINE, "Headers were already sent; cannot send error response again", e);
                } else {
                    logger.log(Level.WARNING, "Client disconnected while sending error response", e);
                }
            } finally {
                try {
                    exchange.close();
                } catch (Exception e) {
                    logger.log(Level.FINE, "Error while closing exchange", e);
                }
            }
        }

    }
}
