package org.tinystruct.http;

import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;

import static org.junit.jupiter.api.Assertions.*;

class LimitedInputStreamTest {

    @Test
    void readsUpToTheLimit() throws IOException {
        InputStream in = new LimitedInputStream(new ByteArrayInputStream(new byte[100]), 100);
        assertEquals(100, in.readAllBytes().length);
    }

    @Test
    void failsOnceTheLimitIsExceeded() {
        InputStream in = new LimitedInputStream(new ByteArrayInputStream(new byte[101]), 100);
        assertThrows(RequestTooLargeException.class, in::readAllBytes);
    }

    @Test
    void singleByteReadsAreCounted() throws IOException {
        InputStream in = new LimitedInputStream(new ByteArrayInputStream(new byte[10]), 3);
        in.read();
        in.read();
        in.read();
        assertThrows(RequestTooLargeException.class, in::read);
    }
}
