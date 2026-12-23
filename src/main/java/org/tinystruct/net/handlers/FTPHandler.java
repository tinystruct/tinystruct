package org.tinystruct.net.handlers;

import org.tinystruct.ApplicationException;
import org.tinystruct.net.URLHandler;
import org.tinystruct.net.URLRequest;
import org.tinystruct.net.URLResponse;

import java.io.IOException;
import java.io.InputStream;
import java.net.URL;
import java.net.URLConnection;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.function.Consumer;
import java.util.logging.Level;
import java.util.logging.Logger;

public class FTPHandler implements URLHandler {
    private static final Logger logger = Logger.getLogger(FTPHandler.class.getName());

    @Override
    public URLResponse handleRequest(URLRequest request) throws ApplicationException {
        try {
            URL url = request.getURL();
            URLConnection connection = url.openConnection();
            
            // Set up basic connection properties
            connection.setDoInput(true);
            connection.setDoOutput(false);
            connection.connect();

            return new FTPResponse(connection);
        } catch (IOException e) {
            logger.log(Level.SEVERE, "Error handling FTP request", e);
            throw new ApplicationException("Error handling FTP request: " + e.getMessage());
        }
    }

    /**
     * @param request
     * @param consumer
     * @return
     * @throws ApplicationException
     */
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

class FTPResponse implements URLResponse {
    private final int statusCode;
    private final String body;
    private final Map<String, List<String>> headers;

    public FTPResponse(URLConnection connection) throws IOException {
        // Basic implementation - can be enhanced based on specific FTP requirements
        this.statusCode = 200; // Default success status
        
        // Read the response body with size cap
        long maxBytes = FileHandler.resolveConfiguredMaxBytes();
        try (InputStream inputStream = connection.getInputStream()) {
            byte[] bytes = HTTPHandler.readBoundedBytes(inputStream, maxBytes);
            this.body = new String(bytes, java.nio.charset.StandardCharsets.UTF_8);
        }
        
        // Get headers
        this.headers = new HashMap<>();
        Map<String, List<String>> connectionHeaders = connection.getHeaderFields();
        if (connectionHeaders != null) {
            this.headers.putAll(connectionHeaders);
        }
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