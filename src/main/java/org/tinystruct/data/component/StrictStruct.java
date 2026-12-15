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

import java.util.Arrays;

import static org.tinystruct.data.component.Struct.*;

/**
 * Syntax check for {@link Builder#parseStrict(String)} and {@link Builders#parseStrict(String)}.
 *
 * <p>The lenient parser behind {@code parse(String)} accepts input that is not JSON: it reads
 * unknown tokens as strings, skips extra commas and ignores content after the document. This
 * class checks the text against the RFC 8259 grammar in one pass, without building anything,
 * so the strict methods can reject bad input before the lenient parser sees it. Only valid
 * documents reach the parser, which handles them correctly.</p>
 *
 * <p>Rejected, among others: trailing commas, missing values, content after the document,
 * comments, single quotes, unquoted or misspelled literals ({@code True}, {@code nul}),
 * {@code NaN}/{@code Infinity}, hex, leading zeros, {@code +1}, {@code .5}, {@code 1.},
 * unescaped control characters in strings, unknown or incomplete escapes, whitespace other
 * than space, tab, line feed and carriage return, and nesting deeper than the limit.</p>
 *
 * <p>The check is iterative, so a deep document cannot overflow the stack, whatever the
 * limit. Duplicate keys are allowed (RFC 8259 permits them; the last one wins).</p>
 */
final class StrictStruct {

    private StrictStruct() {
    }

    /**
     * Checks that {@code json} is one JSON document whose root is an object ({@code root == '{'})
     * or an array ({@code root == '['}), nested at most {@code maxDepth} levels deep (a flat
     * object or array is one level).
     *
     * @throws ApplicationException if the text is not such a document; the message gives the
     *                              character index of the first problem
     */
    static void validate(String json, char root, int maxDepth) throws ApplicationException {
        if (json == null) {
            throw new ApplicationException("Invalid JSON: the input is null");
        }
        final int len = json.length();
        int i = skipWhitespace(json, 0, len);
        if (i >= len) {
            throw error("the document is empty", i);
        }
        if (json.charAt(i) != root) {
            throw error(root == LEFT_BRACE ? "expected '{' at the root" : "expected '[' at the root", i);
        }

        // Kinds of the containers that are open at i: true for an object, false for an array.
        boolean[] objects = new boolean[16];
        int depth = 0;

        while (true) {
            // A value starts at i.
            i = skipWhitespace(json, i, len);
            if (i >= len) {
                throw error("unexpected end of input", i);
            }
            char c = json.charAt(i);
            if (c == LEFT_BRACE || c == LEFT_BRACKETS) {
                if (depth >= maxDepth) {
                    throw error("nesting deeper than " + maxDepth + " levels", i);
                }
                if (depth == objects.length) {
                    objects = Arrays.copyOf(objects, depth * 2);
                }
                boolean object = c == LEFT_BRACE;
                objects[depth++] = object;
                i = skipWhitespace(json, i + 1, len);
                if (i < len && json.charAt(i) == (object ? RIGHT_BRACE : RIGHT_BRACKETS)) {
                    depth--;
                    i++;
                } else {
                    if (object) {
                        i = member(json, i, len);
                    }
                    continue; // the first value of the container starts at i
                }
            } else {
                i = scalar(json, i, len);
            }

            // A value ended at i: close containers until the next value starts, or the document ends.
            while (true) {
                i = skipWhitespace(json, i, len);
                if (depth == 0) {
                    if (i != len) {
                        throw error("unexpected content after the document", i);
                    }
                    return;
                }
                if (i >= len) {
                    throw error("unexpected end of input", i);
                }
                c = json.charAt(i);
                boolean object = objects[depth - 1];
                if (c == COMMA) {
                    i = skipWhitespace(json, i + 1, len);
                    if (object) {
                        i = member(json, i, len);
                    }
                    break; // the next value starts at i
                }
                if (c == (object ? RIGHT_BRACE : RIGHT_BRACKETS)) {
                    depth--;
                    i++;
                    continue;
                }
                throw error(object ? "expected ',' or '}'" : "expected ',' or ']'", i);
            }
        }
    }

    /** Reads an object key and the colon after it; returns the index after the colon. */
    private static int member(String s, int i, int len) throws ApplicationException {
        if (i >= len || s.charAt(i) != QUOTE) {
            throw error("expected a string key", i);
        }
        i = skipWhitespace(s, string(s, i, len), len);
        if (i >= len || s.charAt(i) != COLON) {
            throw error("expected ':' after the key", i);
        }
        return i + 1;
    }

    private static int scalar(String s, int i, int len) throws ApplicationException {
        char c = s.charAt(i);
        switch (c) {
            case QUOTE:
                return string(s, i, len);
            case 't':
                return literal(s, i, len, TRUE_STRING);
            case 'f':
                return literal(s, i, len, FALSE_STRING);
            case 'n':
                return literal(s, i, len, NULL_STRING);
            default:
                if (c == '-' || (c >= '0' && c <= '9')) {
                    return number(s, i, len);
                }
                throw error("unexpected character '" + printable(c) + "'", i);
        }
    }

    /** Reads a string starting at its opening quote; returns the index after the closing quote. */
    private static int string(String s, int i, int len) throws ApplicationException {
        int start = i++;
        while (i < len) {
            char c = s.charAt(i);
            if (c == QUOTE) {
                return i + 1;
            }
            if (c < 0x20) {
                throw error("unescaped control character in a string", i);
            }
            if (c == ESCAPE_CHAR) {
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

    private static int literal(String s, int i, int len, String literal) throws ApplicationException {
        int n = literal.length();
        if (i + n > len || !s.regionMatches(i, literal, 0, n)) {
            throw error("invalid literal, expected " + literal, i);
        }
        return i + n;
    }

    /** Reads {@code -? (0 | [1-9][0-9]*) (. [0-9]+)? ([eE] [+-]? [0-9]+)?}. */
    private static int number(String s, int i, int len) throws ApplicationException {
        int start = i;
        if (s.charAt(i) == '-') {
            i++;
        }
        if (i < len && s.charAt(i) == '0') {
            i++;
        } else if (i < len && s.charAt(i) >= '1' && s.charAt(i) <= '9') {
            i = digits(s, i, len);
        } else {
            throw error("invalid number", start);
        }
        if (i < len && s.charAt(i) == '.') {
            if (i + 1 >= len || !isDigit(s.charAt(i + 1))) {
                throw error("invalid number: a digit must follow '.'", start);
            }
            i = digits(s, i + 1, len);
        }
        if (i < len && (s.charAt(i) == 'e' || s.charAt(i) == 'E')) {
            i++;
            if (i < len && (s.charAt(i) == '+' || s.charAt(i) == '-')) {
                i++;
            }
            if (i >= len || !isDigit(s.charAt(i))) {
                throw error("invalid number: a digit must follow the exponent", start);
            }
            i = digits(s, i, len);
        }
        return i;
    }

    private static int digits(String s, int i, int len) {
        while (i < len && isDigit(s.charAt(i))) {
            i++;
        }
        return i;
    }

    /** RFC 8259 whitespace only: space, tab, line feed, carriage return. */
    private static int skipWhitespace(String s, int i, int len) {
        while (i < len) {
            char c = s.charAt(i);
            if (c != ' ' && c != '\t' && c != '\n' && c != '\r') {
                break;
            }
            i++;
        }
        return i;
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
