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
import java.util.HashMap;
import java.util.Set;
import java.util.logging.Logger;

/**
 * Optimized Builder class represents a key-value data structure, similar to a JSON object.
 * This version includes significant performance improvements over the original implementation.
 */
public class Builder extends HashMap<String, Object> implements Struct {

    private static final long serialVersionUID = 3484789992424316230L;
    private static final Logger logger = Logger.getLogger(Builder.class.getName());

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

    /**
     * Convert the Builder object to its string representation.
     * The output follows JSON format with proper escaping of special characters.
     *
     * @return String representation of the Builder in JSON format
     */
    @Override
    public String toString() {
        // A single value needs no buffer: return its formatted text directly.
        if (this.isSingleValue()) return formatSingleValue(this.value);
        StringBuilder buffer = new StringBuilder(256);
        append(buffer);
        return buffer.toString();
    }

    /**
     * Append this Builder as JSON to {@code buffer}. {@link #toString()} and a parent
     * Builder or Builders call it, so a nested object is written straight into the
     * parent's buffer instead of being built as a separate String and then copied.
     *
     * @param buffer the buffer to write to
     */
    void append(StringBuilder buffer) {
        // Handle single value case
        // The stored value is formatted as-is: a String stays quoted even if it looks like
        // a number, boolean or null, so that parse/toString round trips keep the type.
        if (this.isSingleValue()) {
            buffer.append(formatSingleValue(this.value));
            return;
        }

        buffer.append(LEFT_BRACE);

        Set<Entry<String, Object>> entries = this.entrySet();
        boolean first = true;

        for (Entry<String, Object> entry : entries) {
            if (!first) {
                buffer.append(COMMA);
            }
            first = false;

            appendKeyValue(buffer, entry.getKey(), entry.getValue());
        }

        buffer.append(RIGHT_BRACE);
    }

    /**
     * Optimized single value formatting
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
     * Optimized array formatting
     */
    private String formatArray(Object array) {
        StringBuilder buffer = new StringBuilder();
        append(buffer, array);
        return buffer.toString();
    }

    /**
     * Append an array of any type as a JSON array to {@code buffer}. Nested arrays are
     * written into the same buffer.
     *
     * @param buffer the buffer to write to
     * @param array  an array object, such as {@code Object[]}, {@code int[]} or {@code char[]}
     */
    private void append(StringBuilder buffer, Object array) {
        buffer.append(LEFT_BRACKETS);

        // Index an Object[] directly. java.lang.reflect.Array is only needed for primitive
        // arrays, and it is slower because it checks the array type on every call.
        Object[] objects = array instanceof Object[] a ? a : null;
        int length = objects == null ? Array.getLength(array) : objects.length;
        for (int i = 0; i < length; i++) {
            if (i > 0) {
                buffer.append(COMMA);
            }

            Object element = objects == null ? Array.get(array, i) : objects[i];
            // Characters (from char[] or Object[]) are JSON strings; unquoted they produce invalid JSON.
            if (element instanceof String || element instanceof Character) {
                buffer.append(QUOTE)
                        .append(StringUtilities.escape(element.toString()))
                        .append(QUOTE);
            } else if (element != null && element.getClass().isArray()) {
                // Nested arrays (int[][], Object[] holding arrays) would otherwise print as "[I@1b6d3586".
                append(buffer, element);
            } else {
                buffer.append(element != null ? element.toString() : NULL_STRING);
            }
        }

        buffer.append(RIGHT_BRACKETS);
    }

    /**
     * Optimized key-value pair appending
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
        } else if (value.getClass() == Builder.class) {
            // Exact class check: a subclass may override toString(), so it takes the
            // buffer.append(value) branch below, which calls toString().
            ((Builder) value).append(buffer);
        } else if (value.getClass() == Builders.class) {
            // Exact class check, for the same reason as above.
            ((Builders) value).append(buffer);
        } else if (value instanceof Integer i) {
            // append(int) writes the digits directly, without the temporary String that
            // append(Object) creates through toString(). The output is the same.
            buffer.append(i.intValue());
        } else if (value instanceof Long l) {
            buffer.append(l.longValue());
        } else if (value instanceof Boolean || value instanceof Number ||
                value instanceof Builder || value instanceof Builders) {
            buffer.append(value);
        } else {
            buffer.append(QUOTE)
                    .append(StringUtilities.escape(value.toString()))
                    .append(QUOTE);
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
        StrictStruct.validate(json, LEFT_BRACE, maxDepth);
        parse(json, new ParseContext(maxDepth));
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

            // Find the closing position of the JSON structure
            this.closedPosition = this.seekPosition(resource);

            if (closedPosition > 2) { // Must have content between braces
                String values = resource.substring(1, closedPosition - 1);
                this.parseKeyValuePairs(values, ctx);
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
     * Optimized key-value pairs parsing with reduced method calls
     */
    private void parseKeyValuePairs(String content, ParseContext ctx) throws ApplicationException {
        if (content == null || content.trim().isEmpty()) {
            return;
        }

        int pos = 0;
        int length = content.length();

        while (pos < length) {
            // Skip whitespace
            while (pos < length && Character.isWhitespace(content.charAt(pos))) {
                pos++;
            }

            if (pos >= length) break;

            if (content.charAt(pos) != QUOTE) {
                throw new ApplicationException("Expected quote at position " + pos);
            }

            // Parse key
            pos++; // Skip opening quote
            int keyStart = pos;
            while (pos < length && content.charAt(pos) != QUOTE) {
                if (content.charAt(pos) == ESCAPE_CHAR) {
                    pos++; // Skip escaped character
                }
                pos++;
            }

            if (pos >= length) {
                throw new ApplicationException("Unterminated key");
            }

            String key = StringUtilities.unescape(content.substring(keyStart, pos));
            pos++; // Skip closing quote

            // Skip whitespace and find colon
            while (pos < length && Character.isWhitespace(content.charAt(pos))) {
                pos++;
            }

            if (pos >= length || content.charAt(pos) != COLON) {
                throw new ApplicationException("Expected colon after key");
            }
            pos++; // Skip colon

            // Parse value
            ValueParseResult result = parseValueAtPosition(content, pos, ctx);
            this.put(key, result.value);
            pos = result.nextPosition;

            // Skip comma if present
            while (pos < length && Character.isWhitespace(content.charAt(pos))) {
                pos++;
            }

            if (pos < length && content.charAt(pos) == COMMA) {
                pos++;
            }
        }
    }

    /**
     * Optimized value parsing with position tracking
     */
    private ValueParseResult parseValueAtPosition(String content, int startPos, ParseContext ctx) throws ApplicationException {
        int pos = startPos;
        int length = content.length();

        // Skip whitespace
        while (pos < length && Character.isWhitespace(content.charAt(pos))) {
            pos++;
        }

        if (pos >= length) {
            return new ValueParseResult(null, pos);
        }

        char firstChar = content.charAt(pos);

        if (firstChar == QUOTE) {
            // String value
            pos++; // Skip opening quote
            int valueStart = pos;
            while (pos < length && content.charAt(pos) != QUOTE) {
                if (content.charAt(pos) == ESCAPE_CHAR) {
                    pos++; // Skip escaped character
                }
                pos++;
            }

            if (pos >= length) {
                throw new ApplicationException("Unterminated string value");
            }

            String value = StringUtilities.unescape(content.substring(valueStart, pos));
            pos++; // Skip closing quote

            return new ValueParseResult(value, pos);

        } else if (firstChar == LEFT_BRACE) {
            // Nested object
            int objEnd = findMatchingBrace(content, pos);
            if (objEnd == -1) {
                throw new ApplicationException("Unmatched opening brace");
            }

            Builder nested = new Builder();
            nested.parse(content.substring(pos, objEnd + 1), ctx);

            return new ValueParseResult(nested, objEnd + 1);

        } else if (firstChar == LEFT_BRACKETS) {
            // Array
            int arrayEnd = findMatchingBracket(content, pos);
            if (arrayEnd == -1) {
                throw new ApplicationException("Unmatched opening bracket");
            }

            Builders builders = new Builders();
            builders.parse(content.substring(pos, arrayEnd + 1), ctx);

            return new ValueParseResult(builders, arrayEnd + 1);
        } else {
            // Primitive value (number, boolean, null)
            int valueEnd = findValueEnd(content, pos);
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
     * Find the end of a primitive value
     */
    private int findValueEnd(String content, int start) {
        int pos = start;
        int length = content.length();

        while (pos < length) {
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

        // Try to parse as number without regex first
        if (isNumericFast(trimmed)) {
            return parseNumericValue(trimmed);
        }

        return value; // Return original to preserve whitespace
    }

    /**
     * Fast numeric check without regex
     */
    static boolean isNumericFast(String str) {
        if (str.isEmpty()) return false;

        int start = 0;
        if (str.charAt(0) == '-') {
            if (str.length() == 1) return false;
            start = 1;
        }

        boolean hasDecimal = false;
        boolean hasExponent = false;

        for (int i = start; i < str.length(); i++) {
            char c = str.charAt(i);
            if (Character.isDigit(c)) {
                continue;
            } else if (c == '.' && !hasDecimal && !hasExponent) {
                hasDecimal = true;
            } else if ((c == 'e' || c == 'E') && !hasExponent && i > start) {
                hasExponent = true;
                if (i + 1 < str.length() && (str.charAt(i + 1) == '+' || str.charAt(i + 1) == '-')) {
                    i++; // Skip sign after exponent
                }
            } else {
                return false;
            }
        }

        return true;
    }

    /**
     * Optimized numeric value parsing
     */
    static Number parseNumericValue(String value) {
        try {
            return Integer.parseInt(value);
        } catch (NumberFormatException ignored) {
        }
        try {
            return Long.parseLong(value);
        } catch (NumberFormatException ignored) {
        }
        try {
            return new BigDecimal(value);
        } catch (NumberFormatException ignored) {
        }
        throw new IllegalArgumentException("Invalid number: " + value);
    }

    /**
     * Optimized position seeking with reduced character array allocation
     */
    private int seekPosition(String value) {
        int depth = 0;
        boolean inQuotes = false;
        int length = value.length();

        for (int i = 0; i < length; i++) {
            char c = value.charAt(i);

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
                        return i + 1;
                    }
                }
            }
        }

        return length;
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
