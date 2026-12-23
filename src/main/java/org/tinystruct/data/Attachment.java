package org.tinystruct.data;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Objects;

public class Attachment implements FileEntity {

    private String fileName;
    private String contentType;
    private byte[] content;
    private String contentTransferEncoding;
    private String name; // Field name for this attachment

    /**
     * Returns the original filename in the client's filesystem,
     * as provided by the browser (or other client software).
     *
     * @return the original filename
     */
    @Override
    public String getFilename() {
        return this.fileName;
    }

    /**
     * Set the original filename
     *
     * @param filename the filename.
     */
    @Override
    public void setFilename(String filename) {
        this.fileName = filename;
    }

    /**
     * Returns the content type passed by the browser or null if not defined.
     *
     * @return the content type passed by the browser or null if not defined.
     */
    @Override
    public String getContentType() {
        return this.contentType;
    }

    /**
     * Set the Content Type passed by the browser if defined
     *
     * @param contentType Content Type to set - must be not null
     */
    @Override
    public void setContentType(String contentType) {
        this.contentType = contentType;
    }

    /**
     * Returns the Content-Transfer-Encoding
     *
     * @return the Content-Transfer-Encoding
     */
    @Override
    public String getContentTransferEncoding() {
        return this.contentTransferEncoding;
    }

    /**
     * Set the Content-Transfer-Encoding type from String as 7bit, 8bit or binary
     *
     * @param contentTransferEncoding Content-Transfer-Encoding
     */
    @Override
    public void setContentTransferEncoding(String contentTransferEncoding) {
        this.contentTransferEncoding = contentTransferEncoding;
    }

    /**
     * Returns the size in byte of the InterfaceHttpData
     *
     * @return the size of the InterfaceHttpData
     */
    @Override
    public long length() {
        return this.content.length;
    }

    /**
     * Returns the contents of the file item as an array of bytes.<br>
     * Note: this method will allocate a lot of memory, if the data is currently stored on the file system.
     *
     * @return the contents of the file item as an array of bytes.
     * @throws IOException
     */
    @Override
    public byte[] get() throws IOException {
        return content;
    }

    /**
     * Set the contents of the attachment.
     *
     * @param content the contents of the file item as an array of bytes.
     */
    @Override
    public void setContent(byte[] content) {
        this.content = content;
    }

    /**
     * Writes the attachment content to a server-controlled temporary file and returns it.
     * Never writes directly to the client-supplied {@code fileName}, preventing path traversal
     * and arbitrary file overwrite (CWE-22). Use {@link #saveTo(Path)} to store the file inside
     * a specific directory using its sanitized basename.
     *
     * @return the temporary File containing the attachment bytes
     * @throws IOException if creating or writing the temporary file fails
     */
    @Override
    public File getFile() throws IOException {
        if (this.content == null) throw new IllegalArgumentException("File content is empty.");

        Path path = Files.createTempFile("tinystruct-upload-", safeExtensionSuffix(this.fileName));
        Files.write(path, this.content);
        return path.toFile();
    }

    /**
     * Saves the attachment inside {@code targetDirectory} using the sanitized basename of
     * {@link #getFilename()}, ensuring the resolved destination cannot escape {@code targetDirectory}.
     *
     * @param targetDirectory destination directory
     * @return the written file path
     * @throws IOException if the filename is invalid/unsafe or writing fails
     */
    public Path saveTo(Path targetDirectory) throws IOException {
        if (this.content == null) {
            throw new IllegalArgumentException("File content is empty.");
        }
        Objects.requireNonNull(targetDirectory, "targetDirectory cannot be null");
        String safeName = sanitizeBasename(this.fileName);
        if (safeName == null) {
            throw new IOException("Invalid or unsafe attachment filename");
        }
        Path base = targetDirectory.toAbsolutePath().normalize();
        Path destination = base.resolve(safeName).normalize();
        if (!destination.startsWith(base) || destination.equals(base)) {
            throw new IOException("Attachment destination escapes target directory");
        }
        Files.createDirectories(base);
        return Files.write(destination, this.content);
    }

    private static String sanitizeBasename(String rawFilename) {
        if (rawFilename == null) {
            return null;
        }
        int lastSlash = Math.max(rawFilename.lastIndexOf('/'), rawFilename.lastIndexOf('\\'));
        String candidate = lastSlash >= 0 ? rawFilename.substring(lastSlash + 1) : rawFilename;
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
        while (result.endsWith(".") || result.endsWith(" ")) {
            if (".".equals(result) || "..".equals(result)) {
                return null;
            }
            result = result.substring(0, result.length() - 1);
        }
        if (result.isEmpty() || ".".equals(result) || "..".equals(result)) {
            return null;
        }
        return result;
    }

    private static String safeExtensionSuffix(String rawFilename) {
        String safeName = sanitizeBasename(rawFilename);
        if (safeName != null) {
            int dot = safeName.lastIndexOf('.');
            if (dot > 0 && dot < safeName.length() - 1) {
                String ext = safeName.substring(dot);
                if (ext.length() <= 16 && ext.matches("\\.[A-Za-z0-9_-]+")) {
                    return ext;
                }
            }
        }
        return ".tmp";
    }

    /**
     * Returns the field name for this file.
     *
     * @return the field name for this file
     */
    @Override
    public String getName() {
        return this.name;
    }

    /**
     * Sets the field name for this file.
     *
     * @param name the field name for this file
     */
    @Override
    public void setName(String name) {
        this.name = name;
    }
}
