/*******************************************************************************
 * Copyright  (c) 2013, 2025 James M. ZHOU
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
import org.tinystruct.transfer.http.upload.ContentDisposition;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;

public class MultipartData {

    private final Request<?, InputStream> request;
    private final InputStream inputStream;
    private String boundary;
    private int bufferSize = 4 * 1024;

    public MultipartData(Request<?, InputStream> request) throws ApplicationException {
        this.request = request;
        this.inputStream = request.stream();
        parseRequest();
    }

    private void parseRequest() throws ApplicationException {
        Object contentTypeObj = request.headers().get(Header.CONTENT_TYPE);
        if (contentTypeObj == null)
            throw new ApplicationException("MultipartData: invalid multipart request data");

        String contentType = contentTypeObj.toString();
        boundary = parseBoundary(contentType);

        if (boundary == null || boundary.isEmpty()) {
            throw new ApplicationException("MultipartData: cannot retrieve boundary for multipart request");
        }

        String firstLine = readLine();
        if (firstLine == null || !firstLine.startsWith(boundary)) {
            throw new ApplicationException("MultipartData: invalid multipart request data");
        }
    }

    public static String parseBoundary(String contentType) {
        if (contentType.lastIndexOf("boundary=") != -1) {
            String _boundary = "--" + contentType.substring(contentType.lastIndexOf("boundary=") + 9);
            if (_boundary.endsWith("\n")) {
                return _boundary.substring(0, _boundary.length() - 1);
            }
            return _boundary;
        }
        return null;
    }

    public ContentDisposition getNextPart() throws ApplicationException {
        String disposition = readLine();
        if (disposition != null && disposition.startsWith("Content-Disposition")) {
            disposition = new String(disposition.getBytes(StandardCharsets.ISO_8859_1), StandardCharsets.UTF_8);

            String name = parseForAttribute("name", disposition);
            String filename = parseForAttribute("filename", disposition);
            String contentType = null;

            String line;
            if (filename != null) {
                String contentTypeLine = readLine();
                if (contentTypeLine != null && contentTypeLine.startsWith("Content-Type: ")) {
                    contentType = contentTypeLine.substring(14).trim();
                }
                filename = sanitizeFilename(filename);

                // Skip remaining part headers until the empty separator line (unless contentTypeLine already consumed it)
                if (contentTypeLine != null && !contentTypeLine.trim().isEmpty()) {
                    while ((line = readLine()) != null && !line.trim().isEmpty()) {
                        // skip headers if any
                    }
                }
            } else {
                // Skip until data starts (empty line)
                while ((line = readLine()) != null && !line.trim().isEmpty()) {
                    // skip headers if any
                }
            }

            java.io.ByteArrayOutputStream dataStream = new java.io.ByteArrayOutputStream();

            // This is a bit tricky with standard InputStream as we need to find the boundary
            // For simplicity in this implementation, we read line by line until boundary
            // Note: This might not be efficient for large binary files
            while ((line = readLine()) != null && !line.startsWith(boundary)) {
                try {
                    dataStream.write(line.getBytes(StandardCharsets.ISO_8859_1));
                } catch (IOException e) {
                    throw new ApplicationException(e.getMessage(), e);
                }
            }

            byte[] data = dataStream.toByteArray();
            // Remove trailing CRLF from data if it exists and was part of the multipart formatting
            if (data.length >= 2 && data[data.length-2] == '\r' && data[data.length-1] == '\n') {
                byte[] newData = new byte[data.length - 2];
                System.arraycopy(data, 0, newData, 0, data.length - 2);
                data = newData;
            } else if (data.length >= 1 && data[data.length-1] == '\n') {
                byte[] newData = new byte[data.length - 1];
                System.arraycopy(data, 0, newData, 0, data.length - 1);
                data = newData;
            }

            return new ContentDisposition(name, filename, contentType, data);
        }
        return null;
    }

    private static String parseForAttribute(String attribute, String parseString) {
        String needle = attribute + "=\"";
        int searchFrom = 0;
        while (searchFrom <= parseString.length() - needle.length()) {
            int nameIndex = parseString.indexOf(needle, searchFrom);
            if (nameIndex == -1) {
                return null;
            }
            if (nameIndex == 0) {
                int valueStart = nameIndex + needle.length();
                int endQuoteIndex = parseString.indexOf('"', valueStart);
                return endQuoteIndex != -1 ? parseString.substring(valueStart, endQuoteIndex) : null;
            }
            char prev = parseString.charAt(nameIndex - 1);
            if (prev == ';' || Character.isWhitespace(prev)) {
                int valueStart = nameIndex + needle.length();
                int endQuoteIndex = parseString.indexOf('"', valueStart);
                return endQuoteIndex != -1 ? parseString.substring(valueStart, endQuoteIndex) : null;
            }
            searchFrom = nameIndex + 1;
        }
        return null;
    }

    /**
     * Extracts a safe basename from an untrusted multipart {@code filename} attribute,
     * stripping both Unix ({@code /}) and Windows ({@code \}) path prefixes, control
     * characters, and rejecting empty, {@code .}, or {@code ..} names.
     */
    static String sanitizeFilename(String rawFilename) {
        if (rawFilename == null) {
            return null;
        }
        int lastSlash = Math.max(rawFilename.lastIndexOf('/'), rawFilename.lastIndexOf('\\'));
        String candidate = lastSlash >= 0 ? rawFilename.substring(lastSlash + 1) : rawFilename;
        // Also strip drive prefix on Windows-style "C:evil.txt" without slashes
        int colonIdx = candidate.lastIndexOf(':');
        if (colonIdx >= 0) {
            candidate = candidate.substring(colonIdx + 1);
        }

        StringBuilder cleaned = new StringBuilder(candidate.length());
        for (int i = 0; i < candidate.length(); i++) {
            char c = candidate.charAt(i);
            if (c >= 0x20 && c != 0x7F) {
                cleaned.append(c);
            }
        }
        String result = cleaned.toString().trim();
        // Strip trailing dots/spaces (Windows ADS / device-name hazard)
        while (result.endsWith(".") || result.endsWith(" ")) {
            if (".".equals(result) || "..".equals(result)) {
                return null;
            }
            result = result.substring(0, result.length() - 1);
        }
        if (result.isEmpty() || "..".equals(result)) {
            return null;
        }
        return result;
    }

    protected String readLine() throws ApplicationException {
        java.io.ByteArrayOutputStream baos = new java.io.ByteArrayOutputStream();
        int b;
        try {
            while ((b = inputStream.read()) != -1) {
                baos.write(b);
                if (b == '\n') break;
            }
        } catch (IOException e) {
            throw new ApplicationException(e.getMessage(), e);
        }

        if (baos.size() == 0) return null;
        return baos.toString(StandardCharsets.ISO_8859_1);
    }
}
