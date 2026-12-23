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
package org.tinystruct.http;

import org.tinystruct.ApplicationException;

import java.net.URI;
import java.net.URISyntaxException;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;

public class Reforward {
    private final Response response;
    private final String expectedHost;
    private String fromURL = "/";
    private final String currentURL;

    /**
     * Constructor for Reforward class.
     *
     * @param request  The HTTP request object.
     * @param response The HTTP response object.
     * @throws ApplicationException if an error occurs.
     */
    public Reforward(Request request, Response response) throws ApplicationException {
        this.response = response;

        // Construct the current URL
        if (request.query() != null) {
            this.currentURL = request.uri() + '?' + request.query();
        } else {
            this.currentURL = request.uri();
        }

        Headers headers = request.headers();
        Object hostHeader = headers != null ? headers.get(Header.HOST) : null;
        this.expectedHost = hostHeader != null ? hostHeader.toString().trim() : null;

        // Determine the 'from' URL based on the request (restricted to same-origin relative paths)
        if (request.getParameter("from") != null && !request.getParameter("from").trim().isEmpty()) {
            this.setDefault(request.getParameter("from"));
        } else if (headers != null && headers.get(Header.REFERER) != null) {
            this.fromURL = sanitizeRedirectTarget(headers.get(Header.REFERER).toString(), this.expectedHost);
        } else {
            this.fromURL = "/";
        }

        // Add the current cookies to response header to avoid missing them
        Cookie[] cookies = request.cookies();
        if (cookies != null) {
            ResponseHeaders responseHeaders = new ResponseHeaders(response);
            for (Cookie cookie : cookies) {
                responseHeaders.add(Header.SET_COOKIE.set(cookie));
            }
        }
    }

    /**
     * Set the default 'from' URL. External URLs, protocol-relative URLs ({@code //}),
     * backslash-prefixed paths, and control characters are rejected and fall back to {@code /}.
     *
     * @param url The default 'from' URL.
     * @throws ApplicationException if an error occurs.
     */
    public void setDefault(String url) throws ApplicationException {
        String candidate = url;
        if (candidate != null && (candidate.contains("%3A") || candidate.contains("%3a")
                || candidate.contains("%2F") || candidate.contains("%2f")
                || candidate.contains("%5C") || candidate.contains("%5c"))) {
            try {
                candidate = URLDecoder.decode(candidate, StandardCharsets.UTF_8);
            } catch (IllegalArgumentException ignored) {
                this.fromURL = "/";
                return;
            }
        }
        this.fromURL = sanitizeRedirectTarget(candidate, this.expectedHost);
    }

    /**
     * Match an action and set the 'from' URL accordingly.
     *
     * @param action  The action to match.
     * @param fromURL The 'from' URL to set.
     */
    public void match(String action, String fromURL) {
        if ("".equals(action)) {
            this.fromURL = sanitizeRedirectTarget(fromURL, this.expectedHost);
        }
    }

    static String sanitizeRedirectTarget(String candidate, String expectedHost) {
        if (candidate == null) {
            return "/";
        }
        String trimmed = candidate.trim();
        if (trimmed.isEmpty()) {
            return "/";
        }
        for (int i = 0; i < trimmed.length(); i++) {
            char c = trimmed.charAt(i);
            if (c < 0x20 || c == 0x7F || c == '\\') {
                return "/";
            }
        }

        // Allow same-origin relative paths starting with a single '/' (reject '//' protocol-relative URLs)
        if (trimmed.charAt(0) == '/') {
            if (trimmed.length() > 1 && trimmed.charAt(1) == '/') {
                return "/";
            }
            return trimmed;
        }

        // Allow absolute http(s) URLs only when their authority matches the current request Host,
        // normalizing them down to a same-origin relative path.
        try {
            URI uri = new URI(trimmed);
            String scheme = uri.getScheme();
            if (("http".equalsIgnoreCase(scheme) || "https".equalsIgnoreCase(scheme))
                    && uri.getRawUserInfo() == null
                    && uri.getRawAuthority() != null
                    && expectedHost != null
                    && !expectedHost.isEmpty()
                    && uri.getRawAuthority().equalsIgnoreCase(expectedHost)) {
                String path = uri.getRawPath();
                if (path == null || path.isEmpty()) {
                    path = "/";
                } else if (path.charAt(0) != '/' || (path.length() > 1 && path.charAt(1) == '/')) {
                    return "/";
                }
                StringBuilder rel = new StringBuilder(path);
                if (uri.getRawQuery() != null) {
                    rel.append('?').append(uri.getRawQuery());
                }
                if (uri.getRawFragment() != null) {
                    rel.append('#').append(uri.getRawFragment());
                }
                return rel.toString();
            }
        } catch (URISyntaxException ignored) {
            // Fall through to safe default
        }
        return "/";
    }

    /**
     * Forward the response to the 'from' URL.
     *
     * @return The HTTP response object.
     * @throws ApplicationException if an error occurs.
     */
    public Response forward() throws ApplicationException {
        response.sendRedirect(this.fromURL);

        return response;
    }

    /**
     * Get the current URL encoded.
     *
     * @return The current URL encoded.
     */
    public String getCurrentURL() {
        return URLEncoder.encode(this.currentURL, StandardCharsets.UTF_8);
    }

    /**
     * Get the 'from' URL encoded.
     *
     * @return The 'from' URL encoded.
     */
    public String getFromURL() {
        return URLEncoder.encode(this.fromURL, StandardCharsets.UTF_8);
    }

}
