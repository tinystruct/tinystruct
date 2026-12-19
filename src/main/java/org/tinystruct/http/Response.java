package org.tinystruct.http;

import org.tinystruct.ApplicationException;

import java.nio.ByteBuffer;

public interface Response<T, O> extends Protocol {
    /**
     * Returns the status of this {@link Response}.
     *
     * @return The {@link ResponseStatus} of this {@link Response}
     */
    ResponseStatus status();

    /**
     * Set the status of this {@link Response}.
     *
     * @param status The new status of this {@link Response}
     * @return This {@link Response}
     */
    Response<T, O> setStatus(ResponseStatus status);

    /**
     * Returns the headers of this message.
     * @return The headers of this message
     */
    Headers headers();

    void addHeader(String header, Object value);

    void addCookie(Cookie cookie);

    void sendRedirect(String url) throws ApplicationException;

    void writeAndFlush(byte[] bytes) throws ApplicationException;

    /**
     * Write and flush the remaining bytes from the given {@link ByteBuffer}.
     * Implementations backed by NIO/Netty channels can override this to avoid
     * intermediate {@code byte[]} copies (zero-copy).
     *
     * <p><strong>Ownership contract:</strong> Callers must not mutate the buffer's backing
     * bytes after calling this method, as asynchronous transports (such as Netty) may flush
     * the underlying memory after this method returns. The buffer's {@code position} is
     * advanced to its {@code limit} upon return.</p>
     *
     * @param buffer The {@link ByteBuffer} to write, or {@code null} to flush headers only.
     * @throws ApplicationException If an error occurs while writing.
     */
    default void writeAndFlush(ByteBuffer buffer) throws ApplicationException {
        if (buffer == null) {
            writeAndFlush((byte[]) null);
            return;
        }
        int remaining = buffer.remaining();
        if (remaining == 0) {
            writeAndFlush(new byte[0]);
            return;
        }
        byte[] bytes = new byte[remaining];
        buffer.get(bytes);
        writeAndFlush(bytes);
    }

    O get();

    void close() throws ApplicationException;
}
