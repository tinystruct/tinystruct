package org.tinystruct.system;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.StringReader;
import java.io.UncheckedIOException;
import java.util.ArrayList;
import java.util.List;

/**
 * Test-only oracle: the script splitter that {@code Dispatcher.executeUpdate} (action
 * {@code sql-execute}) used before the sql-execute-scripts bugfix, copied verbatim.
 * <p>
 * The only difference is the input: the original read lines from a {@code FileReader};
 * this copy reads the same lines from a {@link StringReader}, so line splitting
 * ({@link BufferedReader#readLine()}) is identical.
 * <p>
 * Used by the preservation tests to check that the new splitter produces the same statements
 * for scripts in the legacy domain. Do not "fix" this class.
 */
public final class LegacyScriptSplitter {

    private LegacyScriptSplitter() {
    }

    public static List<String> split(String source) {
        try (BufferedReader reader = new BufferedReader(new StringReader(source))) {
            StringBuilder script = new StringBuilder();
            String line;
            while ((line = reader.readLine()) != null) {
                // Skip comments and empty lines
                if (line.trim().startsWith("--") || line.trim().startsWith("//") || line.trim().isEmpty()) {
                    continue;
                }
                script.append(line).append("\n");
            }

            // Parse the script into individual statements respecting string quotes
            // and PostgreSQL dollar-quoting ($tag$...$tag$ or $$...$$).
            List<String> statements = new ArrayList<>();
            StringBuilder currentStmt = new StringBuilder();
            boolean inString = false;
            String dollarTag = null; // non-null when inside a dollar-quoted block

            String fullScript = script.toString();
            for (int i = 0; i < fullScript.length(); i++) {
                char c = fullScript.charAt(i);

                // --- Dollar-quoting detection (PostgreSQL) ---
                if (dollarTag != null) {
                    // Inside a dollar-quoted block: look for the closing tag
                    currentStmt.append(c);
                    if (c == '$' && fullScript.startsWith(dollarTag, i - dollarTag.length() + 1)
                            && i >= dollarTag.length() - 1) {
                        // Verify we matched the full closing tag
                        String candidate = fullScript.substring(i - dollarTag.length() + 1, i + 1);
                        if (candidate.equals(dollarTag)) {
                            dollarTag = null;
                        }
                    }
                    continue;
                }

                if (c == '$' && !inString) {
                    // Check for opening dollar-tag: $$ or $identifier$
                    int tagEnd = fullScript.indexOf('$', i + 1);
                    if (tagEnd > 0) {
                        String candidate = fullScript.substring(i, tagEnd + 1);
                        // Valid dollar-tag: $$ or $word$ (alphanumeric/underscore between $'s)
                        if (candidate.equals("$$") || candidate.matches("\\$[A-Za-z_][A-Za-z0-9_]*\\$")) {
                            dollarTag = candidate;
                            currentStmt.append(candidate);
                            i = tagEnd; // skip past the opening tag
                            continue;
                        }
                    }
                    currentStmt.append(c);
                    continue;
                }

                if (c == '\'') {
                    inString = !inString;
                    currentStmt.append(c);
                } else if (c == ';' && !inString) {
                    String statement = currentStmt.toString().trim();
                    if (!statement.isEmpty()) {
                        statements.add(statement);
                    }
                    currentStmt.setLength(0); // Reset for next statement
                } else {
                    currentStmt.append(c);
                }
            }
            // Add any remaining statement
            if (currentStmt.toString().trim().length() > 0) {
                statements.add(currentStmt.toString().trim());
            }
            return statements;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
