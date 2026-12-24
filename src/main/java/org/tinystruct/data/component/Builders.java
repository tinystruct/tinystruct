/*******************************************************************************
 * Copyright  (c) 2023 James Mover Zhou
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

import java.nio.ByteBuffer;
import java.util.ArrayList;

import static org.tinystruct.data.component.Builder.*;

/**
 * Optimized Builders class represents a collection of Builder objects with improved performance.
 */
public final class Builders extends ArrayList<Builder> implements Struct {

    private static final long serialVersionUID = -6787714840442861559L;

    /**
     * Constructor with optimized initial capacity
     */
    public Builders() {
    }

    // =========================================================================
    // Serialization (JSON String & Direct UTF-8 ByteBuffer)
    // =========================================================================

    /**
     * Serialize all elements of this list into a JSON array {@link String}.
     *
     * <p>All elements are written directly into a single shared {@link StringBuilder}
     * rather than built as separate intermediate strings.</p>
     *
     * @return JSON array string representation
     */
    @Override
    public String toString() {
        if (this.isEmpty()) {
            return "[]";
        }
        StringBuilder buffer = new StringBuilder(Builder.estimateBufferCapacity(this.size()));
        append(buffer);
        return buffer.toString();
    }

    /**
     * Serialize this {@code Builders} array directly to UTF-8 JSON bytes in a {@link ByteBuffer},
     * bypassing intermediate {@link StringBuilder} and {@link String} allocations.
     *
     * <p>The output bytes are guaranteed to match {@code toString().getBytes(StandardCharsets.UTF_8)}.
     * The returned buffer is array-backed, positioned at {@code 0}, with {@code limit} equal to
     * the UTF-8 byte length — ready for zero-copy writes via {@code Response.writeAndFlush(ByteBuffer)}.</p>
     *
     * @return a {@link ByteBuffer} containing the UTF-8 encoded JSON array bytes
     */
    @Override
    public ByteBuffer toByteBuffer() {
        if (this.isEmpty()) {
            return ByteBuffer.wrap(new byte[]{LEFT_BRACKETS, RIGHT_BRACKETS});
        }
        UTF8StructWriter writer = new UTF8StructWriter(Builder.estimateBufferCapacity(this.size()));
        writeTo(writer);
        return writer.toByteBuffer();
    }

    /**
     * Append this list as a JSON array into {@code buffer}. Called by {@link #toString()}
     * and parent {@link Builder} instances so nested arrays share one buffer.
     *
     * @param buffer target character buffer
     */
    void append(StringBuilder buffer) {
        buffer.append(LEFT_BRACKETS);

        boolean first = true;
        for (Builder builder : this) {
            if (!first) {
                buffer.append(COMMA);
            }
            first = false;
            if (builder == null) {
                buffer.append(NULL_STRING);
            } else {
                builder.append(buffer);
            }
        }

        buffer.append(RIGHT_BRACKETS);
    }

    /**
     * Write this list directly as UTF-8 JSON array bytes into {@code writer}.
     * Mirrors {@link #append(StringBuilder)} to guarantee byte-for-byte parity with
     * {@code toString().getBytes(StandardCharsets.UTF_8)}.
     *
     * @param writer target UTF-8 byte writer
     */
    void writeTo(UTF8StructWriter writer) {
        writer.writeByte(LEFT_BRACKETS);

        boolean first = true;
        for (Builder builder : this) {
            if (!first) {
                writer.writeByte(COMMA);
            }
            first = false;
            if (builder == null) {
                writer.writeNull();
            } else {
                builder.writeTo(writer);
            }
        }

        writer.writeByte(RIGHT_BRACKETS);
    }

    /**
     * Optimized parse method with single-pass parsing and reduced method calls
     */
    public void parse(String value) throws ApplicationException {
        parse(value, new ParseContext(ParseContext.DEFAULT_MAX_DEPTH));
    }

    /**
     * Parse a JSON array strictly, following RFC 8259, with the default nesting limit of 1000 levels.
     *
     * <p>{@link #parse(String)} is lenient: it accepts some text that is not JSON, for example
     * {@code [1,,2]}, {@code [tru]} (read as the string {@code "tru"}), content after the closing
     * bracket, or a bare sequence of objects such as {@code {"a":1},{"b":2}}. This method
     * rejects such input instead, which suits data from untrusted clients. Valid JSON gives the
     * same result with both methods.</p>
     *
     * <p>The whole text is checked before this Builders is changed, so it is left as it was
     * when the input is rejected.</p>
     *
     * @param json JSON text whose root is an array
     * @throws ApplicationException if the text is not a single JSON array, or nests too deeply
     * @see #parseStrict(String, int)
     */
    public void parseStrict(String json) throws ApplicationException {
        parseStrict(json, ParseContext.DEFAULT_MAX_DEPTH);
    }

    /**
     * Parse a JSON array strictly, as {@link #parseStrict(String)} does, nested at most
     * {@code maxDepth} levels deep. A flat array is one level, and every nested object or
     * array adds one. A low limit bounds the work a hostile document can cause.
     *
     * @param json     JSON text whose root is an array
     * @param maxDepth maximum nesting depth, from 1 to 1000 (the parser recurses once per level)
     * @throws ApplicationException     if the text is not a single JSON array, or nests deeper than {@code maxDepth}
     * @throws IllegalArgumentException if {@code maxDepth} is less than 1 or more than 1000
     */
    public void parseStrict(String json, int maxDepth) throws ApplicationException {
        if (maxDepth < 1 || maxDepth > ParseContext.DEFAULT_MAX_DEPTH) {
            throw new IllegalArgumentException("maxDepth must be from 1 to " + ParseContext.DEFAULT_MAX_DEPTH + ": " + maxDepth);
        }
        // Checks and builds in one pass; this Builders changes only if the whole text is accepted.
        StrictStruct.parseArray(json, maxDepth, this);
    }

    /**
     * Depth-tracked variant of {@link #parse(String)}, sharing the caller's
     * {@link ParseContext} so array nesting counts against the same budget
     * as object nesting within one top-level document.
     */
    void parse(String value, ParseContext ctx) throws ApplicationException {
        if (value == null || value.isEmpty() || (value = value.trim()).isEmpty()) {
            try (ParseContext.Scope ignored = ctx.enter()) {
                throw new ApplicationException("Invalid array format: missing closing bracket");
            }
        }

        if (value.charAt(0) == LEFT_BRACKETS) {
            parseArrayRange(value, 0, value.length(), ctx);
            return;
        }

        // Handle bare object sequences: {…},{…},{…} (no enclosing brackets) in O(N) without tail substring copies
        try (ParseContext.Scope ignored = ctx.enter()) {
            if (value.charAt(0) == LEFT_BRACE) {
                int pos = 0;
                int length = value.length();
                while (pos < length) {
                    while (pos < length && (Character.isWhitespace(value.charAt(pos)) || value.charAt(pos) == COMMA)) {
                        pos++;
                    }
                    if (pos >= length || value.charAt(pos) != LEFT_BRACE) {
                        break;
                    }
                    Builder builder = new Builder();
                    pos = builder.parseObjectRange(value, pos, length, ctx, true);
                    this.add(builder);
                }
            }
        }
    }

    /**
     * Single-pass, offset-based array parser that avoids pre-scanning matching brackets and
     * avoids copying nested substrings at each recursion level.
     */
    int parseArrayRange(String content, int openBracketPos, int limit, ParseContext ctx) throws ApplicationException {
        try (ParseContext.Scope ignored = ctx.enter()) {
            if (openBracketPos >= limit || content.charAt(openBracketPos) != LEFT_BRACKETS) {
                throw new ApplicationException("Invalid array format: missing opening bracket");
            }
            int pos = openBracketPos + 1;
            while (pos < limit) {
                while (pos < limit && Character.isWhitespace(content.charAt(pos))) {
                    pos++;
                }
                if (pos >= limit) {
                    break;
                }
                if (content.charAt(pos) == RIGHT_BRACKETS) {
                    return pos + 1;
                }

                ElementParseResult result = parseElementAtPosition(content, pos, limit, ctx);
                if (result.element != null) {
                    this.add(result.element);
                }
                pos = result.nextPosition;

                while (pos < limit && (Character.isWhitespace(content.charAt(pos)) || content.charAt(pos) == COMMA)) {
                    pos++;
                }
            }
            throw new ApplicationException("Invalid array format: missing closing bracket");
        }
    }

    @Override
    public Row toData() {
        throw new UnsupportedOperationException("It's not been implemented.");
    }

    /**
     * Parse a single element at the given position within {@code end}
     */
    private ElementParseResult parseElementAtPosition(String content, int pos, int end, ParseContext ctx) throws ApplicationException {
        char firstChar = content.charAt(pos);

        if (firstChar == QUOTE) {
            // String element
            int stringEnd = findStringEnd(content, pos + 1, end);
            if (stringEnd == -1) {
                throw new ApplicationException("Unterminated string in array");
            }

            String value = StringUtilities.unescape(content.substring(pos + 1, stringEnd));
            return new ElementParseResult(new Builder(value), stringEnd + 1);
        } else if (firstChar == LEFT_BRACE) {
            // Object element — parsed in place by offset
            Builder builder = new Builder();
            int nextPos;
            try {
                nextPos = builder.parseObjectRange(content, pos, end, ctx, true);
            } catch (ApplicationException e) {
                if ("Unmatched opening brace".equals(e.getMessage())) {
                    throw new ApplicationException("Unmatched opening brace in array", e);
                }
                throw e;
            }
            return new ElementParseResult(builder, nextPos);
        } else if (firstChar == LEFT_BRACKETS) {
            // Nested array element — parsed in place by offset
            Builders nestedBuilders = new Builders();
            int nextPos;
            try {
                nextPos = nestedBuilders.parseArrayRange(content, pos, end, ctx);
            } catch (ApplicationException e) {
                if ("Invalid array format: missing closing bracket".equals(e.getMessage())) {
                    throw new ApplicationException("Unmatched opening bracket in array", e);
                }
                throw e;
            }

            Object[] objects = new Object[nestedBuilders.size()];
            for (int i = 0; i < nestedBuilders.size(); i++) {
                Builder nested = nestedBuilders.get(i);
                objects[i] = nested.isSingleValue() ? nested.getValue() : nested;
            }

            Builder arrayBuilder = new Builder(objects);
            return new ElementParseResult(arrayBuilder, nextPos);
        } else {
            // Primitive element (number, boolean, null)
            int elementEnd = findElementEnd(content, pos, end);
            String elementStr = content.substring(pos, elementEnd).trim();

            Object parsedValue = parsePrimitiveValue(elementStr);
            if (parsedValue instanceof Number)
                return new ElementParseResult(new Builder((Number) parsedValue), elementEnd);
            if (parsedValue instanceof Boolean)
                return new ElementParseResult(new Builder((Boolean) parsedValue), elementEnd);
            if (parsedValue == null)
                return new ElementParseResult(Builder.ofNull(), elementEnd);
            return new ElementParseResult(new Builder(elementStr), elementEnd);
        }
    }

    /**
     * Helper class for element parsing results
     */
    private static class ElementParseResult {
        final Builder element;
        final int nextPosition;

        ElementParseResult(Builder element, int nextPosition) {
            this.element = element;
            this.nextPosition = nextPosition;
        }
    }

    /**
     * Find the end of a string value within {@code maxEnd}
     */
    private int findStringEnd(String content, int start, int maxEnd) {
        for (int i = start; i < maxEnd; i++) {
            char c = content.charAt(i);
            if (c == ESCAPE_CHAR) {
                i++; // Skip escaped character
                continue;
            }
            if (c == QUOTE) {
                return i;
            }
        }
        return -1;
    }

    /**
     * Find the end of a primitive element
     */
    private int findElementEnd(String content, int start, int maxEnd) {
        for (int i = start; i < maxEnd; i++) {
            char c = content.charAt(i);
            if (c == COMMA || c == RIGHT_BRACKETS) {
                return i;
            }
        }
        return maxEnd;
    }

    /**
     * Check if all elements in this Builders collection are single values
     */
    public boolean allSingleValues() {
        for (Builder builder : this) {
            if (!builder.isSingleValue()) {
                return false;
            }
        }
        return true;
    }

    /**
     * Get all values as an Object array (only works if all elements are single values)
     */
    public Object[] getValuesArray() {
        if (!allSingleValues()) {
            throw new IllegalStateException("Cannot get values array when not all elements are single values");
        }

        Object[] values = new Object[this.size()];
        for (int i = 0; i < this.size(); i++) {
            values[i] = this.get(i).getValue();
        }
        return values;
    }

    /**
     * Clear the collection and reset capacity for reuse
     */
    public void reset() {
        this.clear();
        // Don't shrink the underlying array to avoid repeated allocations
    }

}
