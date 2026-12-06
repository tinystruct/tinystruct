/*******************************************************************************
 * Copyright  (c) 2013, 2026 James M. ZHOU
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
package org.tinystruct.data.tools;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Splits a SQL script into individual statements.
 * <p>
 * The splitter only finds statement boundaries; it never validates or rewrites SQL beyond
 * removing comments described below. It reads the script line by line (line ends {@code \n},
 * {@code \r\n} or {@code \r}) in a single pass and carries one lexical state across lines:
 * <ul>
 *     <li>{@code NORMAL}: ordinary SQL text</li>
 *     <li>{@code SINGLE}: inside {@code '...'}; {@code ''} works by leaving and re-entering</li>
 *     <li>{@code DOUBLE}: inside a {@code "..."} identifier</li>
 *     <li>{@code BACKTICK}: inside a MySQL {@code `...`} identifier</li>
 *     <li>{@code BLOCK_COMMENT}: inside {@code /* ... *}{@code /}; the comment text is kept, so MySQL
 *     {@code /*! ... *}{@code /} and optimizer hints still reach the database</li>
 *     <li>{@code DOLLAR(tag)}: inside a PostgreSQL {@code $$...$$} or {@code $tag$...$tag$} block</li>
 * </ul>
 * <b>Line rules</b>, applied only to a line that starts in {@code NORMAL}:
 * <ul>
 *     <li>a blank line, or a line whose trimmed text starts with {@code --}, is skipped</li>
 *     <li>a line whose trimmed text starts with {@code //} is skipped, unless the current delimiter is
 *     not {@code ;} and the line starts with that delimiter (so {@code //} ends a statement under
 *     {@code DELIMITER //})</li>
 *     <li>a line {@code DELIMITER x} (case-insensitive) changes the delimiter to {@code x} and is not
 *     part of any statement</li>
 * </ul>
 * Lines that start inside a quoted region or comment are kept verbatim, including blank lines and
 * lines starting with {@code --} or {@code //}.
 * <p>
 * <b>Character rules</b> in {@code NORMAL}, in this order:
 * <ol>
 *     <li>the current delimiter, when it is not {@code ;}, ends the statement (checked before
 *     {@code $}, so {@code DELIMITER $$} works)</li>
 *     <li>{@code $} opens a dollar block when the text up to the next {@code $} on the line is
 *     {@code $$} or {@code $identifier$}; the closing tag is searched only after the opening tag</li>
 *     <li>{@code '}, {@code "} and {@code `} open their quoted region; the same character closes it</li>
 *     <li>{@code /*} opens a block comment, closed by the next {@code *}{@code /}</li>
 *     <li>{@code --} drops the rest of the line from the statement text (the line break is kept)</li>
 *     <li>{@code ;}, when it is the delimiter, ends the statement</li>
 * </ol>
 * In every other state only the closing sequence of that state is recognized.
 * <p>
 * Each line is appended followed by {@code \n}. A finished statement is trimmed and kept only if it
 * is not empty; text after the last delimiter is kept the same way. Backslash escapes inside strings
 * and nested block comments are not supported.
 */
public final class SQLScriptSplitter {

    private static final Pattern DELIMITER_LINE = Pattern.compile("(?i)^\\s*DELIMITER\\s+(\\S+)\\s*$");
    private static final Pattern DOLLAR_TAG = Pattern.compile("\\$[A-Za-z_][A-Za-z0-9_]*\\$");
    private static final String DEFAULT_DELIMITER = ";";

    private enum State {NORMAL, SINGLE, DOUBLE, BACKTICK, BLOCK_COMMENT, DOLLAR}

    private SQLScriptSplitter() {
    }

    /**
     * Splits a script into statements.
     *
     * @param script the script text; {@code null} is treated as empty
     * @return the trimmed, non-empty statements in script order, without their delimiters
     */
    public static List<String> split(String script) {
        List<String> statements = new ArrayList<>();
        if (script == null || script.isEmpty()) return statements;

        StringBuilder current = new StringBuilder();
        State state = State.NORMAL;
        String dollarTag = null;
        String delimiter = DEFAULT_DELIMITER;

        for (String line : lines(script)) {
            if (state == State.NORMAL) {
                String trimmed = line.trim();
                if (trimmed.isEmpty() || trimmed.startsWith("--")) continue;
                if (trimmed.startsWith("//")
                        && (DEFAULT_DELIMITER.equals(delimiter) || !trimmed.startsWith(delimiter))) continue;
                Matcher m = DELIMITER_LINE.matcher(line);
                if (m.matches()) {
                    delimiter = m.group(1);
                    continue;
                }
            }

            int i = 0;
            int length = line.length();
            while (i < length) {
                char c = line.charAt(i);
                switch (state) {
                    case NORMAL: {
                        if (!DEFAULT_DELIMITER.equals(delimiter) && line.startsWith(delimiter, i)) {
                            addStatement(statements, current);
                            i += delimiter.length();
                            continue;
                        }
                        if (c == '$') {
                            int tagEnd = line.indexOf('$', i + 1);
                            if (tagEnd > 0) {
                                String candidate = line.substring(i, tagEnd + 1);
                                if (candidate.equals("$$") || DOLLAR_TAG.matcher(candidate).matches()) {
                                    dollarTag = candidate;
                                    state = State.DOLLAR;
                                    current.append(candidate);
                                    i = tagEnd + 1;
                                    continue;
                                }
                            }
                            current.append(c);
                            i++;
                            continue;
                        }
                        if (c == '\'') {
                            state = State.SINGLE;
                        } else if (c == '"') {
                            state = State.DOUBLE;
                        } else if (c == '`') {
                            state = State.BACKTICK;
                        } else if (c == '/' && i + 1 < length && line.charAt(i + 1) == '*') {
                            state = State.BLOCK_COMMENT;
                            current.append("/*");
                            i += 2;
                            continue;
                        } else if (c == '-' && i + 1 < length && line.charAt(i + 1) == '-') {
                            i = length; // drop the rest of the line
                            continue;
                        } else if (c == ';' && DEFAULT_DELIMITER.equals(delimiter)) {
                            addStatement(statements, current);
                            i++;
                            continue;
                        }
                        current.append(c);
                        i++;
                        break;
                    }
                    case SINGLE:
                    case DOUBLE:
                    case BACKTICK: {
                        char close = state == State.SINGLE ? '\'' : state == State.DOUBLE ? '"' : '`';
                        int end = line.indexOf(close, i);
                        if (end < 0) {
                            current.append(line, i, length);
                            i = length;
                        } else {
                            current.append(line, i, end + 1);
                            state = State.NORMAL;
                            i = end + 1;
                        }
                        break;
                    }
                    case BLOCK_COMMENT: {
                        int end = line.indexOf("*/", i);
                        if (end < 0) {
                            current.append(line, i, length);
                            i = length;
                        } else {
                            current.append(line, i, end + 2);
                            state = State.NORMAL;
                            i = end + 2;
                        }
                        break;
                    }
                    case DOLLAR: {
                        int end = line.indexOf(dollarTag, i);
                        if (end < 0) {
                            current.append(line, i, length);
                            i = length;
                        } else {
                            current.append(line, i, end + dollarTag.length());
                            state = State.NORMAL;
                            i = end + dollarTag.length();
                            dollarTag = null;
                        }
                        break;
                    }
                    default:
                        throw new IllegalStateException("Unknown state " + state);
                }
            }
            current.append('\n');
        }

        addStatement(statements, current);
        return statements;
    }

    private static void addStatement(List<String> statements, StringBuilder current) {
        String statement = current.toString().trim();
        if (!statement.isEmpty()) statements.add(statement);
        current.setLength(0);
    }

    /**
     * Splits text into lines the way {@code BufferedReader.readLine()} does: {@code \n}, {@code \r\n}
     * and {@code \r} end a line, and a trailing line end does not produce an extra empty line.
     */
    private static List<String> lines(String text) {
        List<String> lines = new ArrayList<>();
        int start = 0;
        int length = text.length();
        for (int i = 0; i < length; i++) {
            char c = text.charAt(i);
            if (c == '\n' || c == '\r') {
                lines.add(text.substring(start, i));
                if (c == '\r' && i + 1 < length && text.charAt(i + 1) == '\n') i++;
                start = i + 1;
            }
        }
        if (start < length) lines.add(text.substring(start));
        return lines;
    }
}
