package org.tinystruct.net.handlers;

import java.io.File;
import java.io.IOException;
import java.net.URISyntaxException;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.function.Consumer;
import java.util.logging.Level;
import java.util.logging.Logger;

import org.tinystruct.ApplicationException;
import org.tinystruct.net.URLHandler;
import org.tinystruct.net.URLRequest;
import org.tinystruct.net.URLResponse;
import org.tinystruct.system.Settings;

public class FileHandler implements URLHandler {
    public static final String BASE_DIR_SETTING = "net.file.base.dir";
    public static final String MAX_BYTES_SETTING = "net.max.response.bytes";
    static final long DEFAULT_MAX_BYTES = 50L * 1024L * 1024L; // 50 MB

    private static final Logger logger = Logger.getLogger(FileHandler.class.getName());
    private final Path baseDirectory;
    private final long maxBytes;

    public FileHandler() {
        this(resolveConfiguredBaseDir(), resolveConfiguredMaxBytes());
    }

    public FileHandler(Path baseDirectory, long maxBytes) {
        this.baseDirectory = baseDirectory != null ? baseDirectory.toAbsolutePath().normalize() : null;
        this.maxBytes = maxBytes > 0 ? maxBytes : DEFAULT_MAX_BYTES;
    }

    private static Path resolveConfiguredBaseDir() {
        String configured = new Settings().get(BASE_DIR_SETTING);
        if (configured != null && !configured.trim().isEmpty()) {
            return Path.of(configured.trim()).toAbsolutePath().normalize();
        }
        return null;
    }

    static long resolveConfiguredMaxBytes() {
        String configured = new Settings().get(MAX_BYTES_SETTING);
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
        return DEFAULT_MAX_BYTES;
    }

    @Override
    public URLResponse handleRequest(URLRequest request) throws ApplicationException {
        try {
            URL url = request.getURL();
            File file;
            try {
                file = new File(url.toURI());
            } catch (URISyntaxException | IllegalArgumentException e) {
                file = new File(url.getPath());
            }

            if (!file.exists() || !file.isFile()) {
                throw new IOException("File not found: " + file.getPath());
            }
            if (!file.canRead()) {
                throw new IOException("Cannot read file: " + file.getPath());
            }

            Path realTarget = file.toPath().toRealPath();
            if (this.baseDirectory != null) {
                Path realBase = this.baseDirectory.toRealPath();
                if (!realTarget.startsWith(realBase)) {
                    throw new IOException("File path escapes configured base directory");
                }
            }

            long size = Files.size(realTarget);
            if (size > this.maxBytes) {
                throw new IOException("File size (" + size + " bytes) exceeds maximum allowed (" + this.maxBytes + " bytes)");
            }

            return new FileResponse(realTarget.toFile());
        } catch (IOException e) {
            logger.log(Level.SEVERE, "Error handling file request", e);
            throw new ApplicationException("Error handling file request: " + e.getMessage(), e);
        }
    }

    @Override
    public URLResponse handleRequest(URLRequest request, Consumer<String> consumer) throws ApplicationException {
        throw new ApplicationException("Not implemented yet.");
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
}

class FileResponse implements URLResponse {
    private final int statusCode;
    private final String body;
    private final Map<String, List<String>> headers;

    public FileResponse(File file) throws IOException {
        this.statusCode = 200;
        this.body = Files.readString(file.toPath(), StandardCharsets.UTF_8);

        this.headers = new HashMap<>();
        headers.put("Content-Type", Collections.singletonList(Files.probeContentType(file.toPath())));
        headers.put("Content-Length", Collections.singletonList(String.valueOf(file.length())));
        headers.put("Last-Modified", Collections.singletonList(new Date(file.lastModified()).toString()));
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
        return Collections.unmodifiableMap(headers);
    }
} 