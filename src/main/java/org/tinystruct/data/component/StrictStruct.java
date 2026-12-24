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

import java.util.ArrayList;
import java.util.Arrays;

import static org.tinystruct.data.component.Struct.*;

/**
 * Parser behind {@link Builder#parseStrict(String)} and {@link Builders#parseStrict(String)}.
 *
 * <p>The lenient parser behind {@code parse(String)} accepts input that is not JSON: it reads
 * unknown tokens as strings, skips extra commas and ignores content after the document. This
 * class checks the text against the RFC 8259 grammar and builds the document in the same pass.
 * What it builds is what {@code parse(String)} builds for the same valid text: the same
 * {@link Builder}, {@link Builders} and value types, in the same shape.</p>
 *
 * <p>Rejected, among others: trailing commas, missing values, content after the document,
 * comments, single quotes, unquoted or misspelled literals ({@code True}, {@code nul}),
 * {@code NaN}/{@code Infinity}, hex, leading zeros, {@code +1}, {@code .5}, {@code 1.},
 * unescaped control characters in strings, unknown or incomplete escapes, whitespace other
 * than space, tab, line feed and carriage return, and nesting deeper than the limit.</p>
 *
 * <p>The target is changed only once the whole text has been accepted: the root's members or
 * elements are collected first and added at the end, so rejected input leaves it as it was.
 * Nested containers are new objects, which a rejected parse simply drops.</p>
 *
 * <p>The parser is iterative: the open containers are kept on a stack of its own, not the
 * thread's, so no document can overflow the stack, whatever the limit and the thread's stack
 * size. Duplicate keys are allowed (RFC 8259 permits them; the last one wins).</p>
 */
final class StrictStruct {

    /** Integers with at most this many digits always fit a {@code long}. */
    private static final int MAX_LONG_SAFE_DIGITS = 18;

    private final String s;
    private final int len;
    private final int maxDepth;
    private int i;

    /*
     * The open containers, innermost at depth - 1: a Builder (object), a Builders (array) or, for
     * an object root, a RootMembers, which holds the root's members until the whole text is
     * accepted. keys holds each open object's pending key, opens the index of its opening bracket.
     */
    private Object[] containers = new Object[16];
    private String[] keys = new String[16];
    private int[] opens = new int[16];
    private int depth;

    /**
     * The first number that is valid JSON but cannot be represented (an exponent beyond
     * {@link java.math.BigDecimal}'s range). It is thrown only once the whole text has passed the
     * syntax check, so a syntax error anywhere in the text is reported first, as when the text
     * was checked before it was built.
     */
    private IllegalArgumentException unrepresentable;

    private StrictStruct(String s, int maxDepth) {
        this.s = s;
        this.len = s.length();
        this.maxDepth = maxDepth;
    }

    /**
     * Parses {@code json}, one JSON document whose root is an object nested at most
     * {@code maxDepth} levels deep (a flat object is one level), and puts its members into
     * {@code target}.
     *
     * @throws ApplicationException if the text is not such a document; the message gives the
     *                              character index of the first problem, and {@code target}
     *                              is left unchanged
     */
    static void parseObject(String json, int maxDepth, Builder target) throws ApplicationException {
        RootMembers root = (RootMembers) start(json, maxDepth, LEFT_BRACE).parse(new RootMembers());

        ArrayList<Object> pairs = root.pairs;
        for (int m = 0, n = pairs.size(); m < n; m += 2) {
            target.put((String) pairs.get(m), pairs.get(m + 1));
        }
        target.setClosedPosition(root.closedPosition);
    }

    /**
     * Parses {@code json}, one JSON document whose root is an array nested at most
     * {@code maxDepth} levels deep (a flat array is one level), and adds its elements to
     * {@code target}.
     *
     * @throws ApplicationException if the text is not such a document; the message gives the
     *                              character index of the first problem, and {@code target}
     *                              is left unchanged
     */
    static void parseArray(String json, int maxDepth, Builders target) throws ApplicationException {
        Builders elements = (Builders) start(json, maxDepth, LEFT_BRACKETS).parse(new Builders());

        target.addAll(elements);
    }

    /** An object root's members, as key/value pairs in document order, and its length. */
    private static final class RootMembers {
        final ArrayList<Object> pairs = new ArrayList<>();
        int closedPosition;
    }

    private static StrictStruct start(String json, int maxDepth, char root) throws ApplicationException {
        if (json == null) {
            throw new ApplicationException("Invalid JSON: the input is null");
        }
        StrictStruct parser = new StrictStruct(json, maxDepth);
        parser.i = parser.skipWhitespace(0);
        if (parser.i >= parser.len) {
            throw error("the document is empty", parser.i);
        }
        if (json.charAt(parser.i) != root) {
            throw error(root == LEFT_BRACE ? "expected '{' at the root" : "expected '[' at the root", parser.i);
        }
        return parser;
    }

    /**
     * Reads the document whose root opens at {@link #i} into {@code root}, and returns it once
     * the whole text is accepted.
     */
    private Object parse(Object root) throws ApplicationException {
        if (!open(root)) {
            end();
            return root;
        }
        while (true) {
            // The open container's next member or element starts at i.
            Object container = containers[depth - 1];
            if (!(container instanceof Builders)) {
                if (i >= len || s.charAt(i) != QUOTE) {
                    throw error("expected a string key", i);
                }
                keys[depth - 1] = string();
                i = skipWhitespace(i);
                if (i >= len || s.charAt(i) != COLON) {
                    throw error("expected ':' after the key", i);
                }
                i++;
            }

            i = skipWhitespace(i);
            if (i >= len) {
                throw error("unexpected end of input", i);
            }
            char c = s.charAt(i);
            Object value;
            if (c == LEFT_BRACE || c == LEFT_BRACKETS) {
                if (depth >= maxDepth) {
                    throw error("nesting deeper than " + maxDepth + " levels", i);
                }
                Object nested = c == LEFT_BRACE ? new Builder() : new Builders();
                if (open(nested)) {
                    continue; // its first member or element starts at i
                }
                value = nested; // an empty container, already closed
            } else {
                value = scalar(c);
            }

            // A value ended at i: add it, then close containers until the next value starts.
            while (true) {
                add(value);
                i = skipWhitespace(i);
                if (i >= len) {
                    throw error("unexpected end of input", i);
                }
                c = s.charAt(i);
                boolean object = !(containers[depth - 1] instanceof Builders);
                if (c == COMMA) {
                    i = skipWhitespace(i + 1);
                    break;
                }
                if (c != (object ? RIGHT_BRACE : RIGHT_BRACKETS)) {
                    throw error(object ? "expected ',' or '}'" : "expected ',' or ']'", i);
                }
                i++;
                value = close();
                if (depth == 0) {
                    end();
                    return value;
                }
            }
        }
    }

    /**
     * Opens {@code container}, whose bracket is at {@link #i}. Returns {@code false} if it is
     * empty, already closed, with {@link #i} after it; otherwise pushes it and leaves {@link #i}
     * where its first member or element starts.
     */
    private boolean open(Object container) {
        int open = i;
        i = skipWhitespace(i + 1);
        char closer = container instanceof Builders ? RIGHT_BRACKETS : RIGHT_BRACE;
        if (i < len && s.charAt(i) == closer) {
            i++;
            setClosedPosition(container, i - open);
            return false;
        }
        if (depth == containers.length) {
            containers = Arrays.copyOf(containers, depth * 2);
            keys = Arrays.copyOf(keys, depth * 2);
            opens = Arrays.copyOf(opens, depth * 2);
        }
        containers[depth] = container;
        opens[depth] = open;
        depth++;
        return true;
    }

    /** Pops the innermost container, whose closing bracket ends just before {@link #i}. */
    private Object close() {
        depth--;
        Object container = containers[depth];
        containers[depth] = null;
        keys[depth] = null;
        setClosedPosition(container, i - opens[depth]);
        return container;
    }

    /** Records an object's length in characters, as {@link Builder#getClosedPosition()} reports it. */
    private static void setClosedPosition(Object container, int length) {
        if (container instanceof Builder) {
            ((Builder) container).setClosedPosition(length);
        } else if (container instanceof RootMembers) {
            ((RootMembers) container).closedPosition = length;
        }
    }

    /**
     * Adds a finished value to the innermost open container, as the lenient parser represents
     * it there. In an object: a nested object is a {@link Builder}, an array a {@link Builders},
     * {@code null} is {@code null}, and scalars are {@link String}, {@link Boolean} or
     * {@link Number}. In an array every element is a {@link Builder}: a scalar is a single-value
     * Builder, {@code null} is {@link Builder#ofNull()}, and a nested array is a single-value
     * Builder holding an {@code Object[]} of its elements' values.
     */
    private void add(Object value) {
        int top = depth - 1;
        Object container = containers[top];
        if (container instanceof Builders) {
            ((Builders) container).add(element(value));
        } else if (container instanceof Builder) {
            ((Builder) container).put(keys[top], value);
        } else {
            ArrayList<Object> pairs = ((RootMembers) container).pairs;
            pairs.add(keys[top]);
            pairs.add(value);
        }
    }

    private static Builder element(Object value) {
        if (value == null) {
            return Builder.ofNull();
        }
        if (value instanceof Builder) {
            return (Builder) value;
        }
        if (value instanceof Builders) {
            Builders nested = (Builders) value;
            Object[] objects = new Object[nested.size()];
            for (int e = 0; e < objects.length; e++) {
                Builder element = nested.get(e);
                objects[e] = element.isSingleValue() ? element.getValue() : element;
            }
            return new Builder(objects);
        }
        if (value instanceof String) {
            return new Builder((String) value);
        }
        if (value instanceof Boolean) {
            return new Builder((Boolean) value);
        }
        return new Builder((Number) value);
    }

    /** After the root closed: only whitespace may follow, and every number must be representable. */
    private void end() throws ApplicationException {
        i = skipWhitespace(i);
        if (i != len) {
            throw error("unexpected content after the document", i);
        }
        if (unrepresentable != null) {
            throw unrepresentable;
        }
    }

    /** Reads the scalar starting at {@link #i}, whose first character is {@code c}. */
    private Object scalar(char c) throws ApplicationException {
        switch (c) {
            case QUOTE:
                return string();
            case 't':
                literal(TRUE_STRING);
                return Boolean.TRUE;
            case 'f':
                literal(FALSE_STRING);
                return Boolean.FALSE;
            case 'n':
                literal(NULL_STRING);
                return null;
            default:
                return number(c);
        }
    }

    /** Reads the string whose opening quote is at {@link #i}; leaves {@link #i} after the closing quote. */
    private String string() throws ApplicationException {
        int start = i++;
        int contentStart = i;
        boolean escaped = false;
        while (i < len) {
            char c = s.charAt(i);
            if (c == QUOTE) {
                String raw = s.substring(contentStart, i++);
                // The same unescaping as the lenient parser, so both give the same string.
                return escaped ? StringUtilities.unescape(raw) : raw;
            }
            if (c < 0x20) {
                throw error("unescaped control character in a string", i);
            }
            if (c == ESCAPE_CHAR) {
                escaped = true;
                if (++i >= len) {
                    break;
                }
                switch (s.charAt(i)) {
                    case '"': case '\\': case '/': case 'b': case 'f': case 'n': case 'r': case 't':
                        i++;
                        break;
                    case 'u':
                        if (i + 4 >= len) {
                            throw error("incomplete \\u escape", i - 1);
                        }
                        for (int h = 1; h <= 4; h++) {
                            if (!isHexDigit(s.charAt(i + h))) {
                                throw error("invalid \\u escape", i - 1);
                            }
                        }
                        i += 5;
                        break;
                    default:
                        throw error("invalid escape '\\" + printable(s.charAt(i)) + "'", i - 1);
                }
            } else {
                i++;
            }
        }
        throw error("unterminated string", start);
    }

    private void literal(String literal) throws ApplicationException {
        int n = literal.length();
        if (i + n > len || !s.regionMatches(i, literal, 0, n)) {
            throw error("invalid literal, expected " + literal, i);
        }
        i += n;
    }

    /**
     * Reads {@code -? (0 | [1-9][0-9]*) (. [0-9]+)? ([eE] [+-]? [0-9]+)?} starting at
     * {@link #i}, whose first character is {@code c}. An integer of at most 18 digits is
     * built while it is read; anything else is parsed by {@link Builder#parseNumber}, the
     * lenient parser's own number parsing, so both give the same {@link Number} type.
     */
    private Number number(char c) throws ApplicationException {
        if (c != '-' && (c < '0' || c > '9')) {
            throw error("unexpected character '" + printable(c) + "'", i);
        }
        int start = i;
        boolean negative = c == '-';
        if (negative) {
            i++;
        }
        long magnitude = 0;
        int digits = 0;
        if (i < len && s.charAt(i) == '0') {
            i++;
            digits = 1;
        } else if (i < len && s.charAt(i) >= '1' && s.charAt(i) <= '9') {
            while (i < len && isDigit(c = s.charAt(i))) {
                if (digits < MAX_LONG_SAFE_DIGITS) {
                    magnitude = magnitude * 10 + (c - '0');
                }
                digits++;
                i++;
            }
        } else {
            throw error("invalid number", start);
        }
        boolean integral = true;
        if (i < len && s.charAt(i) == '.') {
            if (i + 1 >= len || !isDigit(s.charAt(i + 1))) {
                throw error("invalid number: a digit must follow '.'", start);
            }
            integral = false;
            i = digits(i + 1);
        }
        if (i < len && (s.charAt(i) == 'e' || s.charAt(i) == 'E')) {
            i++;
            if (i < len && (s.charAt(i) == '+' || s.charAt(i) == '-')) {
                i++;
            }
            if (i >= len || !isDigit(s.charAt(i))) {
                throw error("invalid number: a digit must follow the exponent", start);
            }
            integral = false;
            i = digits(i);
        }

        if (integral && digits <= MAX_LONG_SAFE_DIGITS) {
            long v = negative ? -magnitude : magnitude;
            if (v >= Integer.MIN_VALUE && v <= Integer.MAX_VALUE) {
                return (int) v;
            }
            return v;
        }
        try {
            return Builder.parseNumber(s.substring(start, i));
        } catch (IllegalArgumentException e) {
            if (unrepresentable == null) {
                unrepresentable = e;
            }
            return 0; // placeholder: end() throws before anything built is used
        }
    }

    private int digits(int from) {
        int p = from;
        while (p < len && isDigit(s.charAt(p))) {
            p++;
        }
        return p;
    }

    /** RFC 8259 whitespace only: space, tab, line feed, carriage return. */
    private int skipWhitespace(int from) {
        int p = from;
        while (p < len) {
            char c = s.charAt(p);
            if (c != ' ' && c != '\t' && c != '\n' && c != '\r') {
                break;
            }
            p++;
        }
        return p;
    }

    private static boolean isDigit(char c) {
        return c >= '0' && c <= '9';
    }

    private static boolean isHexDigit(char c) {
        return (c >= '0' && c <= '9') || (c >= 'a' && c <= 'f') || (c >= 'A' && c <= 'F');
    }

    private static String printable(char c) {
        return c >= 0x20 && c < 0x7f ? String.valueOf(c) : String.format("\\u%04X", (int) c);
    }

    private static ApplicationException error(String reason, int index) {
        return new ApplicationException("Invalid JSON at index " + index + ": " + reason);
    }
}
