package org.tinystruct.http;

import java.io.IOException;

/**
 * Thrown when a request body exceeds the configured {@code default.http.max_content_length}.
 * The server maps it to HTTP 413.
 */
public class RequestTooLargeException extends IOException {
    public RequestTooLargeException(long limit) {
        super("Request body exceeds the limit of " + limit + " bytes");
    }
}
