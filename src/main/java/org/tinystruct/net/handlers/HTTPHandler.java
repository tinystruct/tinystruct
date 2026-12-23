package org.tinystruct.net.handlers;

import org.brotli.dec.BrotliInputStream;
import org.tinystruct.ApplicationException;
import org.tinystruct.ApplicationRuntimeException;
import org.tinystruct.data.Attachments;
import org.tinystruct.net.URLHandler;
import org.tinystruct.net.URLRequest;
import org.tinystruct.net.URLResponse;
import org.tinystruct.transfer.http.upload.ContentDisposition;

import java.io.*;
import java.net.*;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.function.Consumer;
import java.util.zip.DeflaterInputStream;
import java.util.zip.GZIPInputStream;

import static org.tinystruct.transfer.http.upload.ContentDisposition.LINE;

public class HTTPHandler implements URLHandler {

    public static final String SSRF_PROTECTION_SETTING = "http.ssrf.protection";
    public static final String MAX_RESPONSE_BYTES_SETTING = "http.max.response.bytes";
    static final long DEFAULT_MAX_RESPONSE_BYTES = 50L * 1024L * 1024L; // 50 MB
    private static final int MAX_SSRF_SAFE_REDIRECTS = 5;

    private Boolean followRedirects = true;
    private boolean blockPrivateNetworks = "true".equalsIgnoreCase(new org.tinystruct.system.Settings().get(SSRF_PROTECTION_SETTING));
    private long maxResponseBytes = resolveConfiguredMaxResponseBytes();

    private static long resolveConfiguredMaxResponseBytes() {
        String configured = new org.tinystruct.system.Settings().get(MAX_RESPONSE_BYTES_SETTING);
        if (configured != null && !configured.trim().isEmpty()) {
            try {
                long parsed = Long.parseLong(configured.trim());
                if (parsed > 0) {
                    return parsed;
                }
            } catch (NumberFormatException ignored) {
                // fall back to default
            }
        }
        return DEFAULT_MAX_RESPONSE_BYTES;
    }

    public HTTPHandler setBlockPrivateNetworks(boolean blockPrivateNetworks) {
        this.blockPrivateNetworks = blockPrivateNetworks;
        return this;
    }

    public boolean isBlockPrivateNetworks() {
        return this.blockPrivateNetworks;
    }

    public HTTPHandler setMaxResponseBytes(long maxResponseBytes) {
        if (maxResponseBytes <= 0) {
            throw new IllegalArgumentException("maxResponseBytes must be positive: " + maxResponseBytes);
        }
        this.maxResponseBytes = maxResponseBytes;
        return this;
    }

    public long getMaxResponseBytes() {
        return this.maxResponseBytes;
    }

    @Override
    public URLResponse handleRequest(URLRequest request) throws ApplicationException {
        try {
            HttpResponse<InputStream> response = sendWithRedirectPolicy(request);
            // Auto-detect SSE by Content-Type
            String contentType = findHeaderIgnoreCase(request.getHeaders(), "Content-Type");
            if (contentType != null && contentType.contains("text/event-stream")) {
                return new HTTPResponse(response, System.out::println);
            }

            return new HTTPResponse(response, this.maxResponseBytes);
        } catch (IOException e) {
            if (e instanceof ConnectException) {
                throw new ApplicationException(e.getClass().getSimpleName() + ":Connection Error", e);
            }
            throw new ApplicationException(e.getClass().getSimpleName() + ":" + e.getMessage(), e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new ApplicationException(e.getClass().getSimpleName() + ":" + e.getMessage(), e);
        }
    }

    @Override
    public URLResponse handleRequest(URLRequest request, Consumer<String> consumer) throws ApplicationException {
        try {
            HttpResponse<InputStream> response = sendWithRedirectPolicy(request);
            return new HTTPResponse(response, consumer);
        } catch (IOException e) {
            throw new ApplicationException(e.getClass().getSimpleName() + ":" + e.getMessage(), e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new ApplicationException(e.getClass().getSimpleName() + ":" + e.getMessage(), e);
        }
    }

    private HttpResponse<InputStream> sendWithRedirectPolicy(URLRequest request)
            throws IOException, InterruptedException, ApplicationException {
        HttpRequest initialRequest = buildHttpRequest(request);
        if (!this.blockPrivateNetworks) {
            HttpClient client = buildClient(request, this.followRedirects);
            return client.send(initialRequest, HttpResponse.BodyHandlers.ofInputStream());
        }

        // SSRF protection active: validate every hop's resolved IP and never auto-follow redirects
        validateUriAgainstSsrf(initialRequest.uri());
        HttpClient noRedirectClient = buildClient(request, false);
        HttpRequest currentReq = initialRequest;

        for (int hop = 0; hop <= MAX_SSRF_SAFE_REDIRECTS; hop++) {
            HttpResponse<InputStream> resp = noRedirectClient.send(currentReq, HttpResponse.BodyHandlers.ofInputStream());
            int code = resp.statusCode();
            if (!Boolean.TRUE.equals(this.followRedirects) || !isRedirectStatus(code)) {
                return resp;
            }
            String location = resp.headers().firstValue("Location").orElse(null);
            if (location == null || location.isEmpty()) {
                return resp;
            }
            // Close unused redirect response body before following next hop
            if (resp.body() != null) {
                resp.body().close();
            }
            if (hop == MAX_SSRF_SAFE_REDIRECTS) {
                throw new ApplicationException("Exceeded maximum redirect hops (" + MAX_SSRF_SAFE_REDIRECTS + ")");
            }
            URI nextUri;
            try {
                nextUri = currentReq.uri().resolve(location);
            } catch (IllegalArgumentException e) {
                throw new ApplicationException("Invalid redirect Location header: " + location, e);
            }
            validateUriAgainstSsrf(nextUri);

            HttpRequest.Builder nextBuilder = HttpRequest.newBuilder(nextUri);
            final HttpRequest hopReq = currentReq;
            hopReq.timeout().ifPresent(nextBuilder::timeout);
            hopReq.headers().map().forEach((k, vals) -> {
                if (!"Host".equalsIgnoreCase(k) && !"Content-Length".equalsIgnoreCase(k)
                        && (sameOrigin(hopReq.uri(), nextUri) || !"Authorization".equalsIgnoreCase(k))) {
                    vals.forEach(v -> nextBuilder.header(k, v));
                }
            });
            if (code == 303 || ((code == 301 || code == 302) && "POST".equalsIgnoreCase(currentReq.method()))) {
                nextBuilder.GET();
            } else {
                nextBuilder.method(currentReq.method(), currentReq.bodyPublisher().orElse(HttpRequest.BodyPublishers.noBody()));
            }
            currentReq = nextBuilder.build();
        }
        throw new ApplicationException("Exceeded maximum redirect hops");
    }

    private static boolean isRedirectStatus(int status) {
        return status == 301 || status == 302 || status == 303 || status == 307 || status == 308;
    }

    private static boolean sameOrigin(URI a, URI b) {
        return Objects.equals(a.getScheme(), b.getScheme())
                && Objects.equals(a.getHost(), b.getHost())
                && effectivePort(a) == effectivePort(b);
    }

    private static int effectivePort(URI uri) {
        if (uri.getPort() != -1) {
            return uri.getPort();
        }
        return "https".equalsIgnoreCase(uri.getScheme()) ? 443 : 80;
    }

    static void validateUriAgainstSsrf(URI uri) throws ApplicationException {
        if (uri == null || uri.getScheme() == null) {
            throw new ApplicationException("SSRF guard: missing URI scheme");
        }
        String scheme = uri.getScheme().toLowerCase(Locale.ROOT);
        if (!"http".equals(scheme) && !"https".equals(scheme)) {
            throw new ApplicationException("SSRF guard: disallowed scheme '" + scheme + "'");
        }
        String host = uri.getHost();
        if (host == null || host.trim().isEmpty()) {
            throw new ApplicationException("SSRF guard: missing URI host");
        }
        InetAddress[] addresses;
        try {
            addresses = InetAddress.getAllByName(host);
        } catch (UnknownHostException e) {
            throw new ApplicationException("SSRF guard: unable to resolve host '" + host + "'", e);
        }
        if (addresses.length == 0) {
            throw new ApplicationException("SSRF guard: host '" + host + "' resolved to no addresses");
        }
        for (InetAddress addr : addresses) {
            if (isPrivateOrReservedAddress(addr)) {
                throw new ApplicationException("SSRF guard: blocked non-public target address "
                        + addr.getHostAddress() + " for host '" + host + "'");
            }
        }
    }

    static boolean isPrivateOrReservedAddress(InetAddress addr) {
        if (addr == null) {
            return true;
        }
        if (addr.isAnyLocalAddress()
                || addr.isLoopbackAddress()
                || addr.isLinkLocalAddress()
                || addr.isSiteLocalAddress()
                || addr.isMulticastAddress()) {
            return true;
        }
        byte[] raw = addr.getAddress();
        if (raw.length == 4) {
            int b0 = raw[0] & 0xFF;
            int b1 = raw[1] & 0xFF;
            // 0.0.0.0/8 ("this" network)
            if (b0 == 0) return true;
            // 100.64.0.0/10 (Carrier-Grade NAT, RFC 6598)
            if (b0 == 100 && (b1 & 0xC0) == 64) return true;
            // 169.254.0.0/16 (link-local / cloud metadata)
            if (b0 == 169 && b1 == 254) return true;
            // 240.0.0.0/4 (reserved / broadcast)
            if (b0 >= 240) return true;
        } else if (raw.length == 16) {
            // fc00::/7 (IPv6 Unique Local Addresses, RFC 4193)
            if ((raw[0] & 0xFE) == 0xFC) {
                return true;
            }
            // ::ffff:0:0/96 (IPv4-mapped IPv6) and ::/96 (IPv4-compatible IPv6)
            boolean leadingZeros10 = true;
            for (int i = 0; i < 10; i++) {
                if (raw[i] != 0) {
                    leadingZeros10 = false;
                    break;
                }
            }
            if (leadingZeros10
                    && ((raw[10] == (byte) 0xFF && raw[11] == (byte) 0xFF)
                        || (raw[10] == 0 && raw[11] == 0))) {
                return isEmbeddedIpv4Private(raw, 12);
            }
            // 64:ff9b::/96 (NAT64 well-known prefix, RFC 6052)
            if (raw[0] == 0x00 && raw[1] == 0x64 && raw[2] == (byte) 0xFF && raw[3] == (byte) 0x9B) {
                boolean middleZeros = true;
                for (int i = 4; i < 12; i++) {
                    if (raw[i] != 0) {
                        middleZeros = false;
                        break;
                    }
                }
                if (middleZeros) {
                    return isEmbeddedIpv4Private(raw, 12);
                }
            }
            // 2002::/16 (6to4 prefix, RFC 3056 — embedded IPv4 in bytes 2..5)
            if (raw[0] == 0x20 && raw[1] == 0x02) {
                return isEmbeddedIpv4Private(raw, 2);
            }
        }
        return false;
    }

    private static boolean isEmbeddedIpv4Private(byte[] ipv6Bytes, int offset) {
        try {
            byte[] v4 = Arrays.copyOfRange(ipv6Bytes, offset, offset + 4);
            return isPrivateOrReservedAddress(InetAddress.getByAddress(v4));
        } catch (UnknownHostException e) {
            return true;
        }
    }

    static byte[] readBoundedBytes(InputStream in, long maxBytes) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buffer = new byte[8192];
        long total = 0;
        int n;
        while ((n = in.read(buffer)) != -1) {
            total += n;
            if (total > maxBytes) {
                throw new IOException("Response body exceeds maximum allowed size (" + maxBytes + " bytes)");
            }
            out.write(buffer, 0, n);
        }
        return out.toByteArray();
    }

    @Override
    public CompletableFuture<URLResponse> handleRequestAsync(URLRequest request) {
        return CompletableFuture.supplyAsync(() -> {
            try {
                return handleRequest(request);
            } catch (ApplicationException e) {
                throw new CompletionException(e);
            }
        });
    }

    public void disableFollowRedirects() {
        this.followRedirects = false;
    }

    /**
     * Maximum number of distinct client configurations kept in {@link #CLIENTS}.
     */
    private static final int MAX_CACHED_CLIENTS = 32;

    /**
     * Shared HttpClient instances, one per distinct configuration. HttpClient is
     * thread-safe and owns a connection pool and a selector thread, so reusing it
     * keeps connections alive across requests and avoids creating a new thread and
     * TLS handshake per call. The cache is static because callers usually create a
     * new HTTPHandler per request. Least recently used entries are evicted once the
     * limit is reached; an evicted client is released when no request still uses it.
     */
    private static final Map<ClientKey, HttpClient> CLIENTS =
            Collections.synchronizedMap(new LinkedHashMap<>(16, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<ClientKey, HttpClient> eldest) {
                    return size() > MAX_CACHED_CLIENTS;
                }
            });

    /**
     * The settings that are fixed when an HttpClient is built.
     */
    private record ClientKey(int connectTimeout, boolean followRedirects, Proxy proxy) {
    }

    /**
     * Returns a shared HttpClient with the proxy, redirect and connect-timeout
     * settings derived from the request, building it on first use.
     */
    private HttpClient buildClient(URLRequest request, boolean followRedirects) {
        ClientKey key = new ClientKey(request.getConnectTimeout(), followRedirects, resolveProxy(request));
        return CLIENTS.computeIfAbsent(key, HTTPHandler::newClient);
    }

    private static HttpClient newClient(ClientKey key) {
        HttpClient.Builder builder = HttpClient.newBuilder()
                .connectTimeout(Duration.ofMillis(key.connectTimeout()));

        // Follow redirects
        builder.followRedirects(key.followRedirects()
                ? HttpClient.Redirect.NORMAL
                : HttpClient.Redirect.NEVER);

        if (key.proxy() != null) {
            builder.proxy(ProxySelector.of((InetSocketAddress) key.proxy().address()));
        }

        return builder.build();
    }

    /**
     * Returns the proxy set in the request, or the one configured in the system
     * properties, or null when neither is set.
     */
    private static Proxy resolveProxy(URLRequest request) {
        // Proxy: use the one set in the request or autodetect from system properties
        Proxy proxy = request.getProxy();
        if (proxy == null) {
            if (System.getProperty("https.proxyHost") != null && System.getProperty("https.proxyPort") != null) {
                proxy = new Proxy(Proxy.Type.HTTP, new InetSocketAddress(
                        System.getProperty("https.proxyHost"),
                        Integer.parseInt(System.getProperty("https.proxyPort"))));
            } else if (System.getProperty("http.proxyHost") != null && System.getProperty("http.proxyPort") != null) {
                proxy = new Proxy(Proxy.Type.HTTP, new InetSocketAddress(
                        System.getProperty("http.proxyHost"),
                        Integer.parseInt(System.getProperty("http.proxyPort"))));
            }
        }

        return proxy;
    }

    /**
     * Builds an HttpRequest from the URLRequest, handling query parameters,
     * multipart/form-data, URL-encoded forms, and plain body content.
     */
    HttpRequest buildHttpRequest(URLRequest request) throws IOException {
        String boundary = null;
        URI effectiveUri;

        // Determine if parameters belong in the request body rather than the URL query string
        String contentType = findHeaderIgnoreCase(request.getHeaders(), "Content-Type");
        boolean isMultipart = contentType != null && contentType.toLowerCase(java.util.Locale.ROOT).startsWith("multipart/form-data");
        boolean isFormUrlEncodedBody = isUrlEncodedFormWithBody(request, contentType);

        if (isMultipart) {
            boundary = UUID.randomUUID().toString();
            effectiveUri = URI.create(request.getURL().toString());
        } else if (isFormUrlEncodedBody) {
            // Send application/x-www-form-urlencoded parameters strictly in the request body (not in URL)
            effectiveUri = URI.create(request.getURL().toString());
        } else {
            // Append query parameters if available
            if (request.getParameters() != null && !request.getParameters().isEmpty()) {
                String parameters = buildQuery(request.getParameters());
                String urlStr = request.getURL().toString();
                effectiveUri = URI.create(urlStr.contains("?") ? urlStr + "&" + parameters : urlStr + "?" + parameters);
            } else {
                effectiveUri = URI.create(request.getURL().toString());
            }
        }

        HttpRequest.Builder reqBuilder = HttpRequest.newBuilder()
                .uri(effectiveUri);

        if (request.getReadTimeout() > 0) {
            reqBuilder.timeout(Duration.ofMillis(request.getReadTimeout()));
        }

        // Set headers
        if (request.getHeaders() != null) {
            for (Map.Entry<String, String> header : request.getHeaders().entrySet()) {
                String key = header.getKey();
                // Skip restricted headers that HttpClient manages internally (and Content-Type when boundary overrides it)
                if ("Content-Length".equalsIgnoreCase(key)
                        || "Host".equalsIgnoreCase(key)
                        || (isMultipart && "Content-Type".equalsIgnoreCase(key))) {
                    continue;
                }
                reqBuilder.header(key, header.getValue());
            }
        }

        // Build the request body
        HttpRequest.BodyPublisher bodyPublisher = buildBodyPublisher(request, boundary, contentType);

        if (boundary != null) {
            // Set Content-Type with the generated multipart boundary
            reqBuilder.setHeader("Content-Type", "multipart/form-data; boundary=" + boundary);
        }

        // Set the method with the body publisher — HttpClient natively supports PATCH
        reqBuilder.method(request.getMethod(), bodyPublisher);

        return reqBuilder.build();
    }

    /**
     * Constructs the appropriate BodyPublisher based on the request content.
     */
    private HttpRequest.BodyPublisher buildBodyPublisher(URLRequest request, String boundary, String contentType)
            throws IOException {
        boolean hasBody = request.getBody() != null;
        boolean hasMultipart = boundary != null;
        boolean hasFormData = request.getFormData() != null && request.getFormData().length > 0;
        boolean hasAttachments = request.getAttachments() != null;
        boolean hasUrlEncodedForm = isUrlEncodedFormWithBody(request, contentType);

        if (!hasBody && !hasMultipart && !hasFormData && !hasAttachments && !hasUrlEncodedForm) {
            return HttpRequest.BodyPublishers.noBody();
        }

        if (hasMultipart) {
            return buildMultipartBody(request, boundary);
        } else if (hasUrlEncodedForm) {
            String formBody = buildQuery(request.getParameters());
            return HttpRequest.BodyPublishers.ofString(formBody, StandardCharsets.UTF_8);
        } else if (hasBody) {
            return HttpRequest.BodyPublishers.ofString(request.getBody(), StandardCharsets.UTF_8);
        }

        return HttpRequest.BodyPublishers.noBody();
    }

    private static boolean isUrlEncodedFormWithBody(URLRequest request, String contentType) {
        if (contentType == null || !contentType.toLowerCase(java.util.Locale.ROOT).startsWith("application/x-www-form-urlencoded")) {
            return false;
        }
        if (request.getParameters() == null || request.getParameters().isEmpty()) {
            return false;
        }
        String method = request.getMethod();
        return method != null
                && !"GET".equalsIgnoreCase(method)
                && !"HEAD".equalsIgnoreCase(method)
                && !"DELETE".equalsIgnoreCase(method);
    }

    /**
     * Builds a multipart/form-data body publisher.
     */
    private HttpRequest.BodyPublisher buildMultipartBody(URLRequest request, String boundary) throws IOException {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();

        // Write parameters as multipart parts
        if (request.getParameters() != null && !request.getParameters().isEmpty()) {
            for (Map.Entry<String, Object> entry : request.getParameters().entrySet()) {
                ContentDisposition cd = new ContentDisposition(
                        entry.getKey(),
                        null,
                        "text/plain",
                        entry.getValue().toString().getBytes(StandardCharsets.UTF_8));
                baos.write(("--" + boundary + LINE).getBytes(StandardCharsets.UTF_8));
                baos.write(cd.getTransferBytes());
            }
        }

        // Write explicit form-data parts if available
        if (request.getFormData() != null && request.getFormData().length > 0) {
            for (ContentDisposition cd : request.getFormData()) {
                baos.write(("--" + boundary + LINE).getBytes(StandardCharsets.UTF_8));
                baos.write(cd.getTransferBytes());
            }
        } else if (request.getAttachments() != null) {
            // Write attachments if available
            Attachments attachments = request.getAttachments();
            for (var attachment : attachments.list()) {
                ContentDisposition cd = new ContentDisposition(
                        attachments.getParameterName(),
                        attachment.getFilename(),
                        "binary",
                        attachment.get());
                baos.write(("--" + boundary + LINE).getBytes(StandardCharsets.UTF_8));
                baos.write(cd.getTransferBytes());
            }
        }

        // Write closing boundary
        baos.write(("--" + boundary + "--" + LINE).getBytes(StandardCharsets.UTF_8));

        return HttpRequest.BodyPublishers.ofByteArray(baos.toByteArray());
    }

    private static String findHeaderIgnoreCase(Map<String, String> headers, String targetName) {
        if (headers == null || targetName == null) {
            return null;
        }
        String direct = headers.get(targetName);
        if (direct != null) {
            return direct;
        }
        for (Map.Entry<String, String> entry : headers.entrySet()) {
            if (entry.getKey() != null && targetName.equalsIgnoreCase(entry.getKey())) {
                return entry.getValue();
            }
        }
        return null;
    }

    // Helper: Build query string from parameters.
    private String buildQuery(Map<String, Object> parameters) {
        StringBuilder queryBuilder = new StringBuilder();
        parameters.forEach((key, value) -> {
            if (key == null) {
                return;
            }
            if (!queryBuilder.isEmpty()) {
                queryBuilder.append("&");
            }
            queryBuilder.append(URLEncoder.encode(key, StandardCharsets.UTF_8))
                    .append("=")
                    .append(value != null ? URLEncoder.encode(value.toString(), StandardCharsets.UTF_8) : "");
        });
        return queryBuilder.toString();
    }

}

class HTTPResponse implements URLResponse {
    private final int statusCode;
    private final String body;
    private final Map<String, List<String>> headers;

    /**
     * Constructor for a standard HTTP response.
     */
    public HTTPResponse(HttpResponse<InputStream> response) {
        this(response, HTTPHandler.DEFAULT_MAX_RESPONSE_BYTES);
    }

    public HTTPResponse(HttpResponse<InputStream> response, long maxResponseBytes) {
        this.statusCode = response.statusCode();
        this.headers = response.headers().map();

        try (InputStream in = response.body()) {
            if (in != null) {
                String contentEncoding = response.headers()
                        .firstValue("Content-Encoding").orElse(null);
                try (InputStream decodedStream = getDecodedInputStream(contentEncoding, in)) {
                    byte[] bytes = HTTPHandler.readBoundedBytes(decodedStream, maxResponseBytes);
                    this.body = bytes.length > 0
                            ? new String(bytes, StandardCharsets.UTF_8)
                            : null;
                }
            } else {
                this.body = null;
            }
        } catch (IOException e) {
            throw new ApplicationRuntimeException(e);
        }
    }

    /**
     * Constructor for SSE / chunked streaming.
     */
    public HTTPResponse(HttpResponse<InputStream> response, Consumer<String> onMessage) {
        this.statusCode = response.statusCode();
        this.headers = response.headers().map();
        this.body = null; // SSE mode does not return the entire body content.

        handleSSE(response, onMessage);
    }

    @Override
    public int getStatusCode() {
        return statusCode;
    }

    @Override
    public String getBody() {
        return body;
    }

    @Override
    public Map<String, List<String>> getHeaders() {
        return headers;
    }

    /**
     * Returns a decoded InputStream if the content encoding is supported.
     */
    private static InputStream getDecodedInputStream(String contentEncoding, InputStream in) throws IOException {
        if (contentEncoding != null) {
            switch (contentEncoding.toLowerCase()) {
                case "gzip":
                    return new GZIPInputStream(in);
                case "deflate":
                    return new DeflaterInputStream(in);
                case "br":
                    return new BrotliInputStream(in);
                default:
                    break;
            }
        }
        return in;
    }

    private void handleSSE(HttpResponse<InputStream> response, Consumer<String> listener) {
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(response.body()))) {
            String line;
            while ((line = reader.readLine()) != null) {
                listener.accept(line + "\n");
            }
        } catch (IOException e) {
            throw new ApplicationRuntimeException(e);
        }
    }
}