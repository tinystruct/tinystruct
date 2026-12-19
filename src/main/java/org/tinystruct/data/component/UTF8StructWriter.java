/*******************************************************************************
 * Copyright  (c) 2026 James M. Zhou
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
package org.tinystruct.data.component;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;

/**
 * Package-private growable UTF-8 byte writer for direct JSON serialization of
 * {@link Builder} and {@link Builders} without creating intermediate {@link String}
 * or {@link StringBuilder} instances.
 */
final class UTF8StructWriter {
    /** Maximum safe array length to avoid VM array-header limits and int overflow. */
    private static final int MAX_ARRAY_SIZE = Integer.MAX_VALUE - 8;

    private static final byte[] NULL_BYTES = {'n', 'u', 'l', 'l'};
    private static final byte[] TRUE_BYTES = {'t', 'r', 'u', 'e'};
    private static final byte[] FALSE_BYTES = {'f', 'a', 'l', 's', 'e'};
    private static final byte[] INT_MIN_BYTES = "-2147483648".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] LONG_MIN_BYTES = "-9223372036854775808".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] HEX_DIGITS = {
            '0', '1', '2', '3', '4', '5', '6', '7',
            '8', '9', 'A', 'B', 'C', 'D', 'E', 'F'
    };

    /**
     * ASCII escape classification table matching {@code StringUtilities.escape(String)}:
     * <ul>
     *   <li>{@code 0}: write byte verbatim</li>
     *   <li>{@code > 0}: write {@code '\\'} followed by this ASCII byte</li>
     *   <li>{@code -1}: write 6-byte uppercase hex Unicode escape</li>
     * </ul>
     */
    private static final byte[] ESCAPE_TABLE = new byte[128];

    static {
        for (int i = 0; i < 0x20; i++) {
            ESCAPE_TABLE[i] = -1;
        }
        ESCAPE_TABLE['\\'] = '\\';
        ESCAPE_TABLE['"'] = '"';
        ESCAPE_TABLE['\t'] = 't';
        ESCAPE_TABLE['\n'] = 'n';
        ESCAPE_TABLE['\r'] = 'r';
        ESCAPE_TABLE['\f'] = 'f';
    }

    private byte[] buf;
    private int count;

    UTF8StructWriter(int initialCapacity) {
        this.buf = new byte[Math.max(initialCapacity, 16)];
    }

    private void ensureCapacity(int additional) {
        if (additional < 0) {
            throw new OutOfMemoryError("Required UTF-8 buffer size exceeds maximum array size");
        }
        long needed = (long) count + additional;
        if (needed > buf.length) {
            if (needed > MAX_ARRAY_SIZE) {
                throw new OutOfMemoryError("Required UTF-8 buffer size exceeds maximum array size: " + needed);
            }
            long doubled = (long) buf.length << 1;
            int newCap = (int) Math.min(MAX_ARRAY_SIZE, Math.max(doubled, needed));
            buf = Arrays.copyOf(buf, newCap);
        }
    }

    void writeByte(int b) {
        ensureCapacity(1);
        buf[count++] = (byte) b;
    }

    void writeNull() {
        writeRawBytes(NULL_BYTES);
    }

    void writeBoolean(boolean value) {
        writeRawBytes(value ? TRUE_BYTES : FALSE_BYTES);
    }

    private void writeRawBytes(byte[] bytes) {
        ensureCapacity(bytes.length);
        System.arraycopy(bytes, 0, buf, count, bytes.length);
        count += bytes.length;
    }

    void writeInt(int value) {
        if (value == Integer.MIN_VALUE) {
            writeRawBytes(INT_MIN_BYTES);
            return;
        }
        int v = value;
        boolean negative = v < 0;
        if (negative) {
            v = -v;
        }
        int digits = intDigitCount(v);
        int total = negative ? digits + 1 : digits;
        ensureCapacity(total);
        int pos = count + total;
        count = pos;
        do {
            int q = v / 10;
            buf[--pos] = (byte) ('0' + (v - q * 10));
            v = q;
        } while (v != 0);
        if (negative) {
            buf[--pos] = '-';
        }
    }

    void writeLong(long value) {
        if (value == Long.MIN_VALUE) {
            writeRawBytes(LONG_MIN_BYTES);
            return;
        }
        long v = value;
        boolean negative = v < 0;
        if (negative) {
            v = -v;
        }
        int digits = longDigitCount(v);
        int total = negative ? digits + 1 : digits;
        ensureCapacity(total);
        int pos = count + total;
        count = pos;
        do {
            long q = v / 10;
            buf[--pos] = (byte) ('0' + (v - q * 10));
            v = q;
        } while (v != 0);
        if (negative) {
            buf[--pos] = '-';
        }
    }

    void writeUtf8(String s) {
        if (s == null) {
            writeNull();
            return;
        }
        int len = s.length();
        // Reserve exact ASCII length up front; grow lazily only on multi-byte characters.
        ensureCapacity(len);
        int i = 0;
        while (i < len) {
            char c = s.charAt(i);
            if (c < 0x80) {
                buf[count++] = (byte) c;
                i++;
            } else {
                // Ensure room for up to 4 bytes for this char/surrogate pair plus remaining ASCII chars.
                ensureCapacity(4 + (len - i));
                i = writeNonAscii(s, c, i + 1, len);
            }
        }
    }

    void writeQuotedEscaped(String s) {
        if (s == null) {
            ensureCapacity(2);
            buf[count++] = '"';
            buf[count++] = '"';
            return;
        }
        int len = s.length();
        // Reserve exact ASCII length + 2 quotes up front; grow lazily only on escapes/non-ASCII.
        ensureCapacity(len + 2);
        buf[count++] = '"';
        int i = 0;
        while (i < len) {
            char c = s.charAt(i);
            if (c < 0x80) {
                byte esc = ESCAPE_TABLE[c];
                if (esc == 0) {
                    buf[count++] = (byte) c;
                    i++;
                } else {
                    // Ensure room for up to 6 escape bytes + remaining chars + closing quote.
                    ensureCapacity(6 + (len - i));
                    writeEscapedAscii(c, esc);
                    i++;
                }
            } else {
                // Ensure room for up to 4 UTF-8 bytes + remaining chars + closing quote.
                ensureCapacity(4 + (len - i));
                i = writeNonAscii(s, c, i + 1, len);
            }
        }
        buf[count++] = '"';
    }

    void writeQuotedEscapedChar(char c) {
        ensureCapacity(8);
        buf[count++] = '"';
        if (c < 0x80) {
            byte esc = ESCAPE_TABLE[c];
            if (esc == 0) {
                buf[count++] = (byte) c;
            } else {
                writeEscapedAscii(c, esc);
            }
        } else if (c < 0x800) {
            buf[count++] = (byte) (0xC0 | (c >> 6));
            buf[count++] = (byte) (0x80 | (c & 0x3F));
        } else if (Character.isSurrogate(c)) {
            buf[count++] = '?';
        } else {
            buf[count++] = (byte) (0xE0 | (c >> 12));
            buf[count++] = (byte) (0x80 | ((c >> 6) & 0x3F));
            buf[count++] = (byte) (0x80 | (c & 0x3F));
        }
        buf[count++] = '"';
    }

    private void writeEscapedAscii(char c, byte esc) {
        buf[count++] = '\\';
        if (esc > 0) {
            buf[count++] = esc;
        } else {
            buf[count++] = 'u';
            buf[count++] = HEX_DIGITS[(c >> 12) & 0xF];
            buf[count++] = HEX_DIGITS[(c >> 8) & 0xF];
            buf[count++] = HEX_DIGITS[(c >> 4) & 0xF];
            buf[count++] = HEX_DIGITS[c & 0xF];
        }
    }

    private int writeNonAscii(String s, char c, int nextIndex, int len) {
        if (c < 0x800) {
            buf[count++] = (byte) (0xC0 | (c >> 6));
            buf[count++] = (byte) (0x80 | (c & 0x3F));
        } else if (Character.isHighSurrogate(c) && nextIndex < len && Character.isLowSurrogate(s.charAt(nextIndex))) {
            int cp = Character.toCodePoint(c, s.charAt(nextIndex++));
            buf[count++] = (byte) (0xF0 | (cp >> 18));
            buf[count++] = (byte) (0x80 | ((cp >> 12) & 0x3F));
            buf[count++] = (byte) (0x80 | ((cp >> 6) & 0x3F));
            buf[count++] = (byte) (0x80 | (cp & 0x3F));
        } else if (Character.isSurrogate(c)) {
            buf[count++] = '?';
        } else {
            buf[count++] = (byte) (0xE0 | (c >> 12));
            buf[count++] = (byte) (0x80 | ((c >> 6) & 0x3F));
            buf[count++] = (byte) (0x80 | (c & 0x3F));
        }
        return nextIndex;
    }

    private static int intDigitCount(int v) {
        if (v < 10) return 1;
        if (v < 100) return 2;
        if (v < 1_000) return 3;
        if (v < 10_000) return 4;
        if (v < 100_000) return 5;
        if (v < 1_000_000) return 6;
        if (v < 10_000_000) return 7;
        if (v < 100_000_000) return 8;
        if (v < 1_000_000_000) return 9;
        return 10;
    }

    private static int longDigitCount(long v) {
        long p = 10;
        for (int i = 1; i < 19; i++) {
            if (v < p) return i;
            p *= 10;
        }
        return 19;
    }

    /**
     * Wraps the written bytes {@code [0, count)} directly without copying.
     */
    ByteBuffer toByteBuffer() {
        return ByteBuffer.wrap(buf, 0, count);
    }
}
