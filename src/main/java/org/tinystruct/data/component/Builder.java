/*******************************************************************************
 * Copyright  (c) 2025 James M. Zhou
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

import org.tinystruct.ApplicationException;
import org.tinystruct.system.util.StringUtilities;

import java.io.File;
import java.io.FileNotFoundException;
import java.io.PrintWriter;
import java.lang.reflect.Array;
import java.math.BigDecimal;
import java.nio.ByteBuffer;
import java.util.HashMap;
import java.util.logging.Logger;

/**
 * Optimized Builder class represents a key-value data structure, similar to a JSON object.
 * This version includes significant performance improvements over the original implementation.
 */
public final class Builder extends HashMap<String, Object> implements Struct {

    private static final long serialVersionUID = 3484789992424316230L;
    private static final BigDecimal LONG_MIN = BigDecimal.valueOf(Long.MIN_VALUE);
    private static final BigDecimal LONG_MAX = BigDecimal.valueOf(Long.MAX_VALUE);

    /** Default initial capacity for JSON serialization buffers. */
    static final int DEFAULT_BUFFER_CAPACITY = 256;
    /** Upper bound for size-based initial buffer estimates to avoid over-allocation. */
    static final int MAX_INITIAL_BUFFER_CAPACITY = 65_536;
    /** Estimated bytes/chars per entry or element when sizing a serialization buffer. */
    static final int ESTIMATED_BYTES_PER_ENTRY = 32;

    private int closedPosition = 0;
    private Object value = null;
    /**
     * True when this Builder represents the JSON {@code null} literal as a single value
     * (for example an element of an array), as opposed to an empty object.
     */
    private boolean nullLiteral = false;

    /**
     * Default constructor with optimized initial capacity
     */
    public Builder() {
    }

    /**
     * Constructor that initializes with a string value.
     *
     * @param value The string value to initialize with
     */
    public Builder(String value) {
        this.value = value;
    }

    /**
     * Constructor that initializes with a number value.
     *
     * @param value The number value to initialize with
     */
    public Builder(Number value) {
        this.value = value;
    }

    /**
     * Constructor that initializes with a boolean value.
     *
     * @param value The boolean value to initialize with
     */
    public Builder(Boolean value) {
        this.value = value;
    }

    /**
     * Create a Builder representing the JSON {@code null} literal as a single value.
     *
     * @return a single-value Builder whose value is {@code null}
     */
    static Builder ofNull() {
        Builder builder = new Builder();
        builder.nullLiteral = true;
        return builder;
    }

    /**
     * Constructor that initializes with an array value.
     *
     * @param value The array value to initialize with
     */
    public Builder(Object[] value) {
        this.value = value;
    }

    /**
     * Override of HashMap.put to allow method chaining.
     *
     * @param key   The key to store the value under
     * @param value The value to store
     * @return This Builder instance for method chaining
     */
    @Override
    public Builder put(String key, Object value) {
        super.put(key, value);
        return this;
    }

    /**
     * Check if the Builder represents a single value (not a map).
     *
     * @return true if the Builder represents a single value, false if it's a map
     */
    public boolean isSingleValue() {
        return this.isEmpty() && (this.value != null || this.nullLiteral);
    }

    /**
     * Get the current value of the Builder.
     * This method is only available when the Builder represents a single value (not a map).
     *
     * @return The current value
     * @throws IllegalStateException if the Builder is being used as a map (has key-value pairs)
     */
    public Object getValue() {
        if (!this.isEmpty()) {
            throw new IllegalStateException("getValue() is only available when Builder represents a single value, not a map");
        }
        return this.value;
    }

    // =========================================================================
    // Serialization (JSON String & Direct UTF-8 ByteBuffer)
    // =========================================================================

    /**
     * Serialize this {@code Builder} to a JSON {@link String}.
     *
     * <p>Nested {@link Builder} and {@link Builders} instances are appended directly into a
     * single shared {@link StringBuilder} rather than allocated as intermediate strings.</p>
     *
     * @return JSON string representation of this {@code Builder}
     */
    @Override
    public String toString() {
        if (this.isSingleValue()) {
            return formatSingleValue(this.value);
        }
        if (this.isEmpty()) {
            return "{}";
        }
        StringBuilder buffer = new StringBuilder(estimateBufferCapacity(this.size()));
        append(buffer);
        return buffer.toString();
    }

    /**
     * Serialize this {@code Builder} directly to UTF-8 JSON bytes in a {@link ByteBuffer},
     * bypassing intermediate {@link StringBuilder} and {@link String} allocations.
     *
     * <p>The output bytes are guaranteed to match {@code toString().getBytes(StandardCharsets.UTF_8)}.
     * The returned buffer is array-backed, positioned at {@code 0}, with {@code limit} equal to
     * the UTF-8 byte length — ready for zero-copy writes via {@code Response.writeAndFlush(ByteBuffer)}.</p>
     *
     * @return a {@link ByteBuffer} containing the UTF-8 encoded JSON bytes
     */
    @Override
    public ByteBuffer toByteBuffer() {
        if (!this.isSingleValue() && this.isEmpty()) {
            return ByteBuffer.wrap(new byte[]{LEFT_BRACE, RIGHT_BRACE});
        }
        UTF8StructWriter writer = new UTF8StructWriter(estimateBufferCapacity(this.size()));
        writeTo(writer);
        return writer.toByteBuffer();
    }

    /**
     * Estimate a sensible initial buffer capacity based on entry/element count to reduce
     * intermediate buffer reallocations without over-allocating on very large structures.
     */
    static int estimateBufferCapacity(int elementCount) {
        if (elementCount <= 0) {
            return DEFAULT_BUFFER_CAPACITY;
        }
        long estimated = (long) elementCount * ESTIMATED_BYTES_PER_ENTRY;
        if (estimated <= DEFAULT_BUFFER_CAPACITY) {
            return DEFAULT_BUFFER_CAPACITY;
        }
        return (int) Math.min(estimated, MAX_INITIAL_BUFFER_CAPACITY);
    }

    // --- StringBuilder serialization path ------------------------------------

    /**
     * Append this {@code Builder} as JSON into {@code buffer}. Called by {@link #toString()}
     * and parent {@link Builder}/{@link Builders} instances so nested structures share one buffer.
     *
     * @param buffer target character buffer
     */
    void append(StringBuilder buffer) {
        // Single-value mode: preserve type semantics on parse/toString round trips
        // (a String stays quoted even if its text looks like a number, boolean, or null).
        if (this.isSingleValue()) {
            buffer.append(formatSingleValue(this.value));
            return;
        }

        buffer.append(LEFT_BRACE);

        boolean first = true;
        for (Entry<String, Object> entry : this.entrySet()) {
            if (!first) {
                buffer.append(COMMA);
            }
            first = false;
            appendKeyValue(buffer, entry.getKey(), entry.getValue());
        }

        buffer.append(RIGHT_BRACE);
    }

    /**
     * Format a single scalar or array value for {@link #toString()}.
     */
    private String formatSingleValue(Object val) {
        if (val instanceof String) {
            return QUOTE + StringUtilities.escape(val.toString()) + QUOTE;
        } else if (val != null && val.getClass().isArray()) {
            return formatArray(val);
        } else {
            return val != null ? val.toString() : NULL_STRING;
        }
    }

    /**
     * Format an array value into a standalone JSON array string.
     */
    private String formatArray(Object array) {
        StringBuilder buffer = new StringBuilder(DEFAULT_BUFFER_CAPACITY);
        append(buffer, array);
        return buffer.toString();
    }

    /**
     * Append an array of any component type (primitive, object, or nested) as a JSON array.
     *
     * @param buffer target character buffer
     * @param array  array instance (e.g. {@code Object[]}, {@code int[]}, {@code char[]})
     */
    private void append(StringBuilder buffer, Object array) {
        buffer.append(LEFT_BRACKETS);

        // Index Object[] directly; fall back to java.lang.reflect.Array only for primitive arrays.
        Object[] objects = array instanceof Object[] a ? a : null;
        int length = objects == null ? Array.getLength(array) : objects.length;
        for (int i = 0; i < length; i++) {
            if (i > 0) {
                buffer.append(COMMA);
            }

            Object element = objects == null ? Array.get(array, i) : objects[i];
            if (element == null) {
                buffer.append(NULL_STRING);
            } else if (element instanceof String || element instanceof Character) {
                // Characters (from char[] or Object[]) must be quoted as JSON strings.
                buffer.append(QUOTE)
                        .append(StringUtilities.escape(element.toString()))
                        .append(QUOTE);
            } else if (element.getClass().isArray()) {
                // Recurse into nested arrays instead of printing JVM identity strings like "[I@...".
                append(buffer, element);
            } else if (element instanceof Builder nested) {
                nested.append(buffer);
            } else if (element instanceof Builders nested) {
                nested.append(buffer);
            } else if (element instanceof Integer iv) {
                buffer.append(iv.intValue());
            } else if (element instanceof Long lv) {
                buffer.append(lv.longValue());
            } else if (element instanceof Boolean bv) {
                buffer.append(bv.booleanValue());
            } else {
                buffer.append(element);
            }
        }

        buffer.append(RIGHT_BRACKETS);
    }

    /**
     * Append a single {@code "key":value} entry to {@code buffer}.
     */
    private void appendKeyValue(StringBuilder buffer, String key, Object value) {
        // Keys are unescaped by the parser, so they must be escaped on output.
        buffer.append(QUOTE)
                .append(key != null ? StringUtilities.escape(key) : NULL_STRING)
                .append(QUOTE).append(COLON);

        if (value == null) {
            buffer.append(NULL_STRING);
        } else if (value.getClass().isArray()) {
            append(buffer, value);
        } else if (value instanceof Builder nested) {
            nested.append(buffer);
        } else if (value instanceof Builders nested) {
            nested.append(buffer);
        } else if (value instanceof Integer i) {
            // Write primitive digits directly without allocating a temporary String.
            buffer.append(i.intValue());
        } else if (value instanceof Long l) {
            buffer.append(l.longValue());
        } else if (value instanceof Boolean b) {
            buffer.append(b.booleanValue());
        } else if (value instanceof Number) {
            buffer.append(value);
        } else {
            buffer.append(QUOTE)
                    .append(StringUtilities.escape(value.toString()))
                    .append(QUOTE);
        }
    }

    // --- Direct UTF-8 ByteBuffer serialization path --------------------------

    /**
     * Write this {@code Builder} directly as UTF-8 JSON bytes into {@code writer}.
     * Mirrors {@link #append(StringBuilder)} branch-for-branch to guarantee byte-for-byte
     * parity with {@code toString().getBytes(StandardCharsets.UTF_8)}.
     *
     * @param writer target UTF-8 byte writer
     */
    void writeTo(UTF8StructWriter writer) {
        if (this.isSingleValue()) {
            writeSingleValue(writer, this.value);
            return;
        }

        writer.writeByte(LEFT_BRACE);

        boolean first = true;
        for (Entry<String, Object> entry : this.entrySet()) {
            if (!first) {
                writer.writeByte(COMMA);
            }
            first = false;
            writeKeyValue(writer, entry.getKey(), entry.getValue());
        }

        writer.writeByte(RIGHT_BRACE);
    }

    /**
     * Write a single scalar or array value directly as UTF-8 JSON bytes.
     */
    private void writeSingleValue(UTF8StructWriter writer, Object val) {
        if (val == null) {
            writer.writeNull();
        } else if (val instanceof String s) {
            writer.writeQuotedEscaped(s);
        } else if (val.getClass().isArray()) {
            writeArray(writer, val);
        } else if (val instanceof Integer i) {
            writer.writeInt(i);
        } else if (val instanceof Long l) {
            writer.writeLong(l);
        } else if (val instanceof Boolean b) {
            writer.writeBoolean(b);
        } else {
            writer.writeUtf8(val.toString());
        }
    }

    /**
     * Write an array of any component type directly as UTF-8 JSON bytes.
     */
    private void writeArray(UTF8StructWriter writer, Object array) {
        writer.writeByte(LEFT_BRACKETS);

        Object[] objects = array instanceof Object[] a ? a : null;
        int length = objects == null ? Array.getLength(array) : objects.length;
        for (int i = 0; i < length; i++) {
            if (i > 0) {
                writer.writeByte(COMMA);
            }

            Object element = objects == null ? Array.get(array, i) : objects[i];
            if (element == null) {
                writer.writeNull();
            } else if (element instanceof String s) {
                writer.writeQuotedEscaped(s);
            } else if (element instanceof Character c) {
                writer.writeQuotedEscapedChar(c);
            } else if (element.getClass().isArray()) {
                writeArray(writer, element);
            } else if (element instanceof Builder nested) {
                nested.writeTo(writer);
            } else if (element instanceof Builders nested) {
                nested.writeTo(writer);
            } else if (element instanceof Integer iv) {
                writer.writeInt(iv);
            } else if (element instanceof Long lv) {
                writer.writeLong(lv);
            } else if (element instanceof Boolean bv) {
                writer.writeBoolean(bv);
            } else {
                writer.writeUtf8(element.toString());
            }
        }

        writer.writeByte(RIGHT_BRACKETS);
    }

    /**
     * Write a single {@code "key":value} entry directly as UTF-8 JSON bytes.
     */
    private void writeKeyValue(UTF8StructWriter writer, String key, Object value) {
        if (key != null) {
            writer.writeQuotedEscaped(key);
        } else {
            writer.writeByte(QUOTE);
            writer.writeNull();
            writer.writeByte(QUOTE);
        }
        writer.writeByte(COLON);

        if (value == null) {
            writer.writeNull();
        } else if (value.getClass().isArray()) {
            writeArray(writer, value);
        } else if (value instanceof Builder nested) {
            nested.writeTo(writer);
        } else if (value instanceof Builders nested) {
            nested.writeTo(writer);
        } else if (value instanceof Integer i) {
            writer.writeInt(i);
        } else if (value instanceof Long l) {
            writer.writeLong(l);
        } else if (value instanceof Boolean b) {
            writer.writeBoolean(b);
        } else if (value instanceof Number) {
            writer.writeUtf8(value.toString());
        } else {
            writer.writeQuotedEscaped(value.toString());
        }
    }


    /**
     * Parse the resource string and populate the Builder object with key-value pairs.
     * The input string should be in JSON format.
     *
     * @param resource JSON string to parse
     * @throws ApplicationException If the data format is invalid or parsing fails
     */
    @Override
    public void parse(String resource) throws ApplicationException {
        parse(resource, new ParseContext(ParseContext.DEFAULT_MAX_DEPTH));
    }

    /**
     * Parse a JSON object strictly, following RFC 8259, with the default nesting limit of 1000 levels.
     *
     * <p>{@link #parse(String)} is lenient: it accepts some text that is not JSON, for example
     * {@code {"a":1,}}, {@code {"a":tru}} (read as the string {@code "tru"}) or content after the
     * closing brace. This method rejects such input instead, which suits data from untrusted
     * clients. Valid JSON gives the same result with both methods.</p>
     *
     * <p>The whole text is checked before this Builder is changed, so it is left as it was
     * when the input is rejected.</p>
     *
     * @param json JSON text whose root is an object
     * @throws ApplicationException if the text is not a single JSON object, or nests too deeply
     * @see #parseStrict(String, int)
     */
    public void parseStrict(String json) throws ApplicationException {
        parseStrict(json, ParseContext.DEFAULT_MAX_DEPTH);
    }

    /**
     * Parse a JSON object strictly, as {@link #parseStrict(String)} does, nested at most
     * {@code maxDepth} levels deep. A flat object is one level, and every nested object or
     * array adds one. A low limit bounds the work a hostile document can cause.
     *
     * @param json     JSON text whose root is an object
     * @param maxDepth maximum nesting depth, from 1 to 1000 (the parser recurses once per level)
     * @throws ApplicationException     if the text is not a single JSON object, or nests deeper than {@code maxDepth}
     * @throws IllegalArgumentException if {@code maxDepth} is less than 1 or more than 1000
     */
    public void parseStrict(String json, int maxDepth) throws ApplicationException {
        if (maxDepth < 1 || maxDepth > ParseContext.DEFAULT_MAX_DEPTH) {
            throw new IllegalArgumentException("maxDepth must be from 1 to " + ParseContext.DEFAULT_MAX_DEPTH + ": " + maxDepth);
        }
        // Checks and builds in one pass; this Builder changes only if the whole text is accepted.
        StrictStruct.parseObject(json, maxDepth, this);
    }

    /**
     * Depth-tracked variant of {@link #parse(String)}, sharing one
     * {@link ParseContext} across the whole mutually-recursive
     * Builder/Builders call tree for a single top-level document.
     */
    void parse(String resource, ParseContext ctx) throws ApplicationException {
        try (ParseContext.Scope scope = ctx.enter()) {
            if (resource == null || resource.isEmpty()) {
                return;
            }

            resource = resource.trim();
            if (resource.isEmpty()) {
                return;
            }

            if (resource.charAt(0) == QUOTE) {
                throw new ApplicationException("Invalid data format:" + resource);
            }

            if (resource.charAt(0) != LEFT_BRACE || resource.charAt(resource.length() - 1) != RIGHT_BRACE) {
                throw new ApplicationException("Invalid data format:" + resource);
            }

            // Find the closing position and parse key-value pairs in a single zero-copy pass
            int nextPos = parseObjectRange(resource, 0, resource.length(), ctx, false);
            this.closedPosition = nextPos;
        }
    }

    /**
     * Single-pass, offset-based object parser that avoids pre-scanning matching braces and
     * avoids copying nested substrings at each recursion level (preventing O(N^2) CPU/memory DoS).
     *
     * @param content      full JSON source string
     * @param openBracePos index of {@code '{'} in {@code content}
     * @param limit        exclusive upper bound in {@code content}
     * @param ctx          shared recursion-depth tracker
     * @param enterScope   whether to enter a new {@link ParseContext} scope (true for nested calls)
     * @return index immediately after the matching closing {@code '}'}
     */
    int parseObjectRange(String content, int openBracePos, int limit, ParseContext ctx, boolean enterScope)
            throws ApplicationException {
        ParseContext.Scope scope = enterScope ? ctx.enter() : null;
        try {
            if (openBracePos >= limit || content.charAt(openBracePos) != LEFT_BRACE) {
                throw new ApplicationException("Invalid data format");
            }
            int pos = openBracePos + 1;
            while (pos < limit) {
                while (pos < limit && Character.isWhitespace(content.charAt(pos))) {
                    pos++;
                }
                if (pos >= limit) {
                    break;
                }
                char ch = content.charAt(pos);
                if (ch == RIGHT_BRACE) {
                    this.closedPosition = (pos - openBracePos) + 1;
                    return pos + 1;
                }
                if (ch != QUOTE) {
                    throw new ApplicationException("Expected quote at position " + (pos - openBracePos));
                }

                // Parse key
                pos++; // Skip opening quote
                int keyStart = pos;
                while (pos < limit && content.charAt(pos) != QUOTE) {
                    if (content.charAt(pos) == ESCAPE_CHAR) {
                        pos++; // Skip escaped character
                    }
                    pos++;
                }
                if (pos >= limit) {
                    throw new ApplicationException("Unterminated key");
                }
                String key = StringUtilities.unescape(content.substring(keyStart, pos));
                pos++; // Skip closing quote

                // Skip whitespace and find colon
                while (pos < limit && Character.isWhitespace(content.charAt(pos))) {
                    pos++;
                }
                if (pos >= limit || content.charAt(pos) != COLON) {
                    throw new ApplicationException("Expected colon after key");
                }
                pos++; // Skip colon

                // Parse value in place
                ValueParseResult result = parseValueAtPosition(content, pos, limit, ctx);
                this.put(key, result.value);
                pos = result.nextPosition;

                while (pos < limit && Character.isWhitespace(content.charAt(pos))) {
                    pos++;
                }
                if (pos < limit && content.charAt(pos) == COMMA) {
                    pos++;
                }
            }
            throw new ApplicationException("Unmatched opening brace");
        } finally {
            if (scope != null) {
                scope.close();
            }
        }
    }

    /**
     * Get the position of the closing brace in the JSON structure.
     *
     * @return Position of the closing brace.
     */
    public int getClosedPosition() {
        return closedPosition;
    }

    /**
     * Set the position of the closing brace in the JSON structure.
     *
     * @param closedPosition Position of the closing brace.
     */
    public void setClosedPosition(int closedPosition) {
        this.closedPosition = closedPosition;
    }

    /**
     * Optimized value parsing with offset bounds (no nested substring copying or double scanning).
     */
    private ValueParseResult parseValueAtPosition(String content, int startPos, int limit, ParseContext ctx) throws ApplicationException {
        int pos = startPos;

        // Skip whitespace
        while (pos < limit && Character.isWhitespace(content.charAt(pos))) {
            pos++;
        }

        if (pos >= limit) {
            return new ValueParseResult(null, pos);
        }

        char firstChar = content.charAt(pos);

        if (firstChar == QUOTE) {
            // String value
            pos++; // Skip opening quote
            int valueStart = pos;
            while (pos < limit && content.charAt(pos) != QUOTE) {
                if (content.charAt(pos) == ESCAPE_CHAR) {
                    pos++; // Skip escaped character
                }
                pos++;
            }

            if (pos >= limit) {
                throw new ApplicationException("Unterminated string value");
            }

            String value = StringUtilities.unescape(content.substring(valueStart, pos));
            pos++; // Skip closing quote

            return new ValueParseResult(value, pos);

        } else if (firstChar == LEFT_BRACE) {
            // Nested object — parsed directly by offset without pre-scanning or substring slicing
            Builder nested = new Builder();
            int nextPos = nested.parseObjectRange(content, pos, limit, ctx, true);
            return new ValueParseResult(nested, nextPos);

        } else if (firstChar == LEFT_BRACKETS) {
            // Nested array — parsed directly by offset without pre-scanning or substring slicing
            Builders builders = new Builders();
            int nextPos = builders.parseArrayRange(content, pos, limit, ctx);
            return new ValueParseResult(builders, nextPos);
        } else {
            // Primitive value (number, boolean, null)
            int valueEnd = findValueEnd(content, pos, limit);
            String valueStr = content.substring(pos, valueEnd).trim();
            Object value = parsePrimitiveValue(valueStr);

            return new ValueParseResult(value, valueEnd);
        }
    }

    /**
     * Helper class for value parsing results
     */
    private static class ValueParseResult {
        final Object value;
        final int nextPosition;

        ValueParseResult(Object value, int nextPosition) {
            this.value = value;
            this.nextPosition = nextPosition;
        }
    }

    /**
     * Find the end of a primitive value within {@code limit}
     */
    private int findValueEnd(String content, int start, int limit) {
        int pos = start;

        while (pos < limit) {
            char c = content.charAt(pos);
            if (c == COMMA || c == RIGHT_BRACE || c == RIGHT_BRACKETS) {
                break;
            }
            pos++;
        }

        return pos;
    }

    /**
     * Optimized brace matching
     */
    static int findMatchingBrace(String content, int start) {
        int depth = 0;
        boolean inQuotes = false;

        for (int i = start; i < content.length(); i++) {
            char c = content.charAt(i);

            if (inQuotes && c == ESCAPE_CHAR) {
                i++; // Skip escaped character inside string
                continue;
            }

            if (c == QUOTE) {
                inQuotes = !inQuotes;
            } else if (!inQuotes) {
                if (c == LEFT_BRACE) {
                    depth++;
                } else if (c == RIGHT_BRACE) {
                    depth--;
                    if (depth == 0) {
                        return i;
                    }
                }
            }
        }

        return -1;
    }

    /**
     * Optimized bracket matching
     */
    static int findMatchingBracket(String content, int start) {
        int depth = 0;
        boolean inQuotes = false;

        for (int i = start; i < content.length(); i++) {
            char c = content.charAt(i);

            if (inQuotes && c == ESCAPE_CHAR) {
                i++; // Skip escaped character inside string
                continue;
            }

            if (c == QUOTE) {
                inQuotes = !inQuotes;
            } else if (!inQuotes) {
                if (c == LEFT_BRACKETS) {
                    depth++;
                } else if (c == RIGHT_BRACKETS) {
                    depth--;
                    if (depth == 0) {
                        return i;
                    }
                }
            }
        }

        return -1;
    }

    /**
     * Optimized primitive value parsing with reduced regex usage
     */
    static Object parsePrimitiveValue(Object value) {
        if (value == null) {
            return null;
        }

        String trimmed = value.toString().trim();
        if (trimmed.isEmpty()) {
            return value; // Preserve original if only whitespace
        }

        // Fast path for common cases
        if (NULL_STRING.equals(trimmed)) {
            return null;
        }

        if (TRUE_STRING.equalsIgnoreCase(trimmed)) {
            return Boolean.TRUE;
        }

        if (FALSE_STRING.equalsIgnoreCase(trimmed)) {
            return Boolean.FALSE;
        }

        Number number = parseNumber(trimmed);
        if (number != null) {
            return number;
        }

        return value; // Return original to preserve whitespace
    }

    /**
     * Parse a number token as the narrowest of {@link Integer}, {@link Long} or {@link BigDecimal}
     * that holds it, or return {@code null} when the token is not shaped like a number, so the
     * caller keeps it as text.
     *
     * <p>A number is an optional {@code -}, then digits ({@link Character#isDigit}, as
     * {@link Integer#parseInt} accepts them) with at most one {@code .} and at most one exponent
     * ({@code e} or {@code E}, not first, optionally followed by {@code +} or {@code -}). An integer
     * within {@code int} range is an {@code Integer}, one within {@code long} range a {@code Long},
     * and anything else (a fraction, an exponent, or a larger integer) a {@code BigDecimal}.</p>
     *
     * <p>One scan both checks the shape and tells an integer from a fraction, so the token is read
     * once before it is parsed, and no {@link NumberFormatException} is thrown and caught on the way.
     * Trying each type in turn threw once for every long and twice for every fraction, and those
     * exceptions cost more than the rest of parsing a number-heavy document.</p>
     *
     * @param value trimmed token
     * @return the number, or {@code null} if {@code value} is not shaped like a number
     * @throws IllegalArgumentException if the token is shaped like a number but is not one
     *                                  (for example {@code 1e} or {@code .})
     */
    static Number parseNumber(String value) {
        int length = value.length();
        int start = (length > 0 && value.charAt(0) == '-') ? 1 : 0;
        if (length == start) {
            return null; // empty, or a lone '-'
        }

        boolean hasDecimal = false;
        boolean hasExponent = false;
        for (int i = start; i < length; i++) {
            char c = value.charAt(i);
            if ((c >= '0' && c <= '9') || Character.isDigit(c)) {
                continue;
            }
            if (c == '.' && !hasDecimal && !hasExponent) {
                hasDecimal = true;
            } else if ((c == 'e' || c == 'E') && !hasExponent && i > start) {
                hasExponent = true;
                if (i + 1 < length && (value.charAt(i + 1) == '+' || value.charAt(i + 1) == '-')) {
                    i++; // Skip sign after exponent
                }
            } else {
                return null;
            }
        }

        try {
            if (!hasDecimal && !hasExponent) {
                // Every char after the sign is a digit, and a BMP digit is one char.
                int digits = length - start;
                if (digits <= 18) {
                    // At most 18 digits always fits a long.
                    long v = Long.parseLong(value);
                    if (v >= Integer.MIN_VALUE && v <= Integer.MAX_VALUE) {
                        return (int) v;
                    }
                    return v;
                }
                // Longer tokens (19+ digits, possibly leading zeros): decide by value, not length,
                // as Integer.parseInt / Long.parseLong would.
                BigDecimal big = new BigDecimal(value);
                if (big.compareTo(LONG_MIN) >= 0 && big.compareTo(LONG_MAX) <= 0) {
                    long v = big.longValue();
                    if (v >= Integer.MIN_VALUE && v <= Integer.MAX_VALUE) {
                        return (int) v;
                    }
                    return v;
                }
                return big;
            }
            return new BigDecimal(value);
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("Invalid number: " + value, e);
        }
    }

    @Override
    public Row toData() {
        Row row = new Row();
        Field field = new Field();

        for (Entry<String, Object> entry : this.entrySet()) {
            FieldInfo info = new FieldInfo();
            info.set("name", entry.getKey());
            info.set("value", entry.getValue());
            field.append(entry.getKey(), info);
        }

        row.append(field);
        return row;
    }

    public void saveAsFile(File file) throws ApplicationException {
        try (PrintWriter writer = new PrintWriter(file)) {
            writer.write(this.toString());
        } catch (FileNotFoundException e) {
            throw new ApplicationException(e.getMessage(), e);
        }
    }

    /**
     * Return the value of the key from a single value or the hash map.
     *
     * @param key the key whose associated value is to be returned
     * @return value
     */
    @Override
    public Object get(Object key) {
        if (this.isSingleValue() && this.value instanceof Object[] objects) {
            return objects[Integer.parseInt(key.toString())];
        }
        return super.get(key);
    }

    @Override
    public int size() {
        if (this.isSingleValue() && this.value instanceof Object[]) {
            return ((Object[]) this.value).length;
        }
        return this.keySet().size();
    }
}
