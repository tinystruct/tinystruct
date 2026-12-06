package org.tinystruct.data.tools;

import org.junit.jupiter.api.Test;
import org.tinystruct.system.LegacyScriptSplitter;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Unit and property tests for {@link SQLScriptSplitter}.
 * <p>
 * The unit tests cover one grammar rule each. The property tests use a seeded {@link Random}
 * (the project has no PBT library), so a failing case can be reproduced from the seed and the
 * case number:
 * <ul>
 *     <li>round trip: statements generated from the extended grammar (all quote types, block
 *     comments, dollar blocks, trailing {@code --} comments, {@code DELIMITER} sections), joined
 *     with the active delimiter, split back into the same statements</li>
 *     <li>legacy equivalence: for scripts in the legacy domain, the splitter returns exactly what
 *     the pre-fix splitter ({@link LegacyScriptSplitter}) returns</li>
 * </ul>
 * <b>Validates: Requirements 2.5, 2.6, 2.7, 2.8, 2.10, 3.1</b>
 */
class SQLScriptSplitterTest {

    private static final long ROUND_TRIP_SEED = 20240613L;
    private static final long LEGACY_SEED = 20240614L;
    private static final int CASES = 500;

    // ================================================================== unit tests, one per rule

    @Test
    void singleQuotedStringKeepsSemicolonAndDoubledQuote() {
        assertEquals(List.of("INSERT INTO t VALUES ('a;b', 'it''s; fine')", "SELECT 1"),
                SQLScriptSplitter.split("INSERT INTO t VALUES ('a;b', 'it''s; fine');SELECT 1"));
    }

    @Test
    void doubleQuotedIdentifierKeepsSemicolonQuoteAndDoubledQuote() {
        assertEquals(List.of("SELECT \"a;b\", \"say \"\"hi'\"\" \" FROM t", "SELECT 2"),
                SQLScriptSplitter.split("SELECT \"a;b\", \"say \"\"hi'\"\" \" FROM t; SELECT 2;"));
    }

    @Test
    void backtickIdentifierKeepsSemicolonQuoteAndDoubledBacktick() {
        assertEquals(List.of("SELECT `a;b`, `x``y;'` FROM t", "SELECT 2"),
                SQLScriptSplitter.split("SELECT `a;b`, `x``y;'` FROM t; SELECT 2;"));
    }

    @Test
    void blockCommentIsKeptAndIgnoredForSplitting() {
        assertEquals(List.of("/* a; 'b */ SELECT /*+ hint; */ 1", "/*! 40101 SET x=1 */"),
                SQLScriptSplitter.split("/* a; 'b */ SELECT /*+ hint; */ 1; /*! 40101 SET x=1 */;"));
    }

    @Test
    void multiLineBlockCommentKeepsCommentLikeAndBlankLines() {
        assertEquals(List.of("/* header\n-- not removed\n\n*/\nSELECT 1"),
                SQLScriptSplitter.split("/* header\n-- not removed\n\n*/\nSELECT 1;"));
    }

    @Test
    void trailingDashCommentIsDropped() {
        assertEquals(List.of("SELECT 1", "SELECT 2"),
                SQLScriptSplitter.split("SELECT 1; -- it's; done\nSELECT 2 -- don't\n;"));
    }

    @Test
    void commentOnlyFragmentIsNotAStatement() {
        assertEquals(List.of("SELECT 1"), SQLScriptSplitter.split("SELECT 1; -- trailing; comment"));
        assertEquals(List.of(), SQLScriptSplitter.split("; -- x;\n;"));
    }

    @Test
    void delimiterSlashKeepsProcedureBodyTogether() {
        String body = "CREATE PROCEDURE p() BEGIN SELECT 1; SELECT 2; END";
        assertEquals(List.of(body, "SELECT 3"),
                SQLScriptSplitter.split("DELIMITER //\n" + body + " //\nDELIMITER ;\nSELECT 3;"));
    }

    @Test
    void delimiterDollarKeepsTriggerBodyTogether() {
        String body = "CREATE TRIGGER tr BEFORE INSERT ON t FOR EACH ROW BEGIN SET NEW.a = 'x;y'; END";
        assertEquals(List.of(body, "SELECT 1"),
                SQLScriptSplitter.split("delimiter $$\n" + body + "$$\nDELIMITER ;\nSELECT 1;\n"));
    }

    @Test
    void slashAloneEndsStatementUnderDelimiterSlash() {
        assertEquals(List.of("CREATE PROCEDURE p()\nBEGIN\n  SELECT 1;\nEND"),
                SQLScriptSplitter.split("DELIMITER //\nCREATE PROCEDURE p()\nBEGIN\n  SELECT 1;\nEND\n//\nDELIMITER ;\n"));
        // Under the default delimiter a // line is still a comment.
        assertEquals(List.of("SELECT 1"), SQLScriptSplitter.split("// note; here\nSELECT 1;\n//\n"));
    }

    @Test
    void multiLineStringKeepsCommentLikeAndBlankLines() {
        assertEquals(List.of("INSERT INTO t VALUES ('a;\n-- keep\n// keep\n\nend')"),
                SQLScriptSplitter.split("INSERT INTO t VALUES ('a;\n-- keep\n// keep\n\nend');"));
        assertEquals(List.of("CREATE FUNCTION f() RETURNS int AS $$\n-- keep\n\nSELECT 1;\n$$ LANGUAGE sql"),
                SQLScriptSplitter.split("CREATE FUNCTION f() RETURNS int AS $$\n-- keep\n\nSELECT 1;\n$$ LANGUAGE sql;"));
    }

    @Test
    void emptyDollarBodyIsClosed() {
        assertEquals(List.of("SELECT $$$$", "SELECT 1"), SQLScriptSplitter.split("SELECT $$$$; SELECT 1;"));
        assertEquals(List.of("SELECT $tag$$tag$", "SELECT 2"), SQLScriptSplitter.split("SELECT $tag$$tag$; SELECT 2;"));
    }

    @Test
    void crlfLineEndingsAreNormalized() {
        assertEquals(List.of("SELECT 1", "SELECT 'a\nb'"),
                SQLScriptSplitter.split("SELECT 1;\r\n-- c\r\nSELECT 'a\r\nb';\r\n"));
    }

    @Test
    void emptyAndWhitespaceOnlyScriptsGiveNoStatements() {
        assertEquals(List.of(), SQLScriptSplitter.split(null));
        assertEquals(List.of(), SQLScriptSplitter.split(""));
        assertEquals(List.of(), SQLScriptSplitter.split("   \n\t\n\r\n"));
        assertEquals(List.of(), SQLScriptSplitter.split("-- only\n// comments\n"));
    }

    @Test
    void legacyRulesStillApply() {
        assertEquals(List.of("UPDATE t\n    SET a = 'x -- y'\n  WHERE id = 1", "INSERT INTO t VALUES (2)"),
                SQLScriptSplitter.split("-- header\n\nUPDATE t\n    SET a = 'x -- y'\n  WHERE id = 1;\n// note\n  INSERT INTO t VALUES (2)"));
    }

    // ================================================================== property: extended-grammar round trip

    @Test
    void generatedExtendedGrammarScriptsRoundTrip() {
        Random random = new Random(ROUND_TRIP_SEED);
        List<String> counterexamples = new ArrayList<>();
        int failures = 0;
        for (int c = 0; c < CASES; c++) {
            Generated g = generateExtended(random, c);
            List<String> actual = SQLScriptSplitter.split(g.script);
            if (!actual.equals(g.expected)) {
                failures++;
                if (counterexamples.size() < 5) {
                    counterexamples.add("case " + c + " (seed " + ROUND_TRIP_SEED + "): script=" + quote(g.script)
                            + "\n    expected=" + quoteAll(g.expected) + "\n    actual  =" + quoteAll(actual));
                }
            }
        }
        assertEquals(0, failures, failures + "/" + CASES + " generated scripts did not round trip:\n"
                + String.join("\n", counterexamples));
    }

    // ================================================================== property: legacy equivalence

    @Test
    void legacyDomainScriptsSplitLikeTheOldSplitter() {
        Random random = new Random(LEGACY_SEED);
        List<String> counterexamples = new ArrayList<>();
        int failures = 0;
        for (int c = 0; c < CASES; c++) {
            String script = generateLegacy(random, c);
            List<String> expected = LegacyScriptSplitter.split(script);
            List<String> actual = SQLScriptSplitter.split(script);
            if (!actual.equals(expected)) {
                failures++;
                if (counterexamples.size() < 5) {
                    counterexamples.add("case " + c + " (seed " + LEGACY_SEED + "): script=" + quote(script)
                            + "\n    legacy=" + quoteAll(expected) + "\n    actual=" + quoteAll(actual));
                }
            }
        }
        assertEquals(0, failures, failures + "/" + CASES + " legacy scripts split differently:\n"
                + String.join("\n", counterexamples));
    }

    // ================================================================== generators

    private static final class Generated {
        final String script;
        final List<String> expected;

        Generated(String script, List<String> expected) {
            this.script = script;
            this.expected = expected;
        }
    }

    private static final String[] WORDS = {"a", "t", "x1", "FROM", "WHERE", "=", "1", "(", ")", ",", "AND"};
    private static final String[] SINGLE_PARTS = {"a", ";", "''", "--", "//", "\"", "`", "/*", "*/", "$$", "\n-- x\n", "\n\n", " "};
    private static final String[] DOUBLE_PARTS = {"a", ";", "'", "\"\"", "--", "`", "/*", "\n\n"};
    private static final String[] BACKTICK_PARTS = {"a", ";", "'", "``", "--", "\"", "/*", "\n-- x\n"};
    private static final String[] BLOCK_PARTS = {"a", ";", "'", "\"", "`", "--", "$$", "\n-- x\n", "\n\n", "\n// y\n", " "};
    private static final String[] DOLLAR_PARTS = {"a", ";", "'", "\"", "--", "//", "\n-- x\n", "\n\n", " ", "$1"};
    private static final String[] TRAILING_COMMENTS = {" -- it's; done", " --", "\t-- \"x\"; `y` /* z", " -- $$ //"};

    private static String quoted(Random r, char open, char close, String[] parts) {
        StringBuilder sb = new StringBuilder().append(open);
        int n = r.nextInt(4);
        for (int i = 0; i < n; i++) sb.append(parts[r.nextInt(parts.length)]);
        return sb.append(close).toString();
    }

    /** One token that is safe in NORMAL state under the given delimiter. */
    private static String token(Random r, String delimiter) {
        int kind = r.nextInt(9);
        if (kind == 5 && "$$".equals(delimiter)) kind = 6; // no dollar blocks under DELIMITER $$
        switch (kind) {
            case 0:
                return quoted(r, '\'', '\'', SINGLE_PARTS);
            case 1:
                return quoted(r, '"', '"', DOUBLE_PARTS);
            case 2:
                return quoted(r, '`', '`', BACKTICK_PARTS);
            case 3: {
                StringBuilder sb = new StringBuilder("/*");
                int n = r.nextInt(4);
                for (int i = 0; i < n; i++) sb.append(BLOCK_PARTS[r.nextInt(BLOCK_PARTS.length)]);
                return sb.append("*/").toString();
            }
            case 4:
                if (!";".equals(delimiter)) return "BEGIN SET a = 1; SET b = 2; END";
                return WORDS[r.nextInt(WORDS.length)];
            case 5: {
                String tag = r.nextBoolean() ? "$$" : "$fn$";
                StringBuilder sb = new StringBuilder(tag);
                int n = r.nextInt(4);
                for (int i = 0; i < n; i++) sb.append(DOLLAR_PARTS[r.nextInt(DOLLAR_PARTS.length)]);
                return sb.append(tag).toString();
            }
            default:
                return WORDS[r.nextInt(WORDS.length)];
        }
    }

    /**
     * Builds a script from the extended grammar together with the statements it must split into.
     * Statements start with {@code SELECT}; tokens are joined with a space or a line break plus
     * indentation. {@code DELIMITER //}, {@code DELIMITER $$} and {@code DELIMITER ;} lines may
     * appear between statements. Each statement ends with the active delimiter (on the same line or
     * on its own line), optionally followed by a trailing {@code --} comment, or has a trailing
     * comment before a delimiter line. Half of the scripts use {@code \r\n} line ends.
     */
    private static Generated generateExtended(Random r, int caseNo) {
        StringBuilder script = new StringBuilder();
        List<String> expected = new ArrayList<>();
        String delimiter = ";";
        int n = 1 + r.nextInt(5);
        for (int i = 0; i < n; i++) {
            int seps = r.nextInt(3);
            for (int s = 0; s < seps; s++) {
                switch (r.nextInt(4)) {
                    case 0:
                        script.append("\n");
                        break;
                    case 1:
                        script.append("  -- section; it's ").append(caseNo).append("\n");
                        break;
                    case 2:
                        if (";".equals(delimiter)) script.append("// note; here\n");
                        break;
                    default: {
                        String[] options = {";", "//", "$$"};
                        delimiter = options[r.nextInt(options.length)];
                        script.append(r.nextBoolean() ? "DELIMITER " : "delimiter ").append(delimiter).append("\n");
                        break;
                    }
                }
            }

            StringBuilder stmt = new StringBuilder("SELECT");
            int tokens = 1 + r.nextInt(6);
            for (int t = 0; t < tokens; t++) {
                stmt.append(r.nextInt(5) == 0 ? "\n  " : " ").append(token(r, delimiter));
            }
            String statement = stmt.toString();
            script.append(statement);
            expected.add(statement);

            boolean last = i == n - 1;
            if (last && r.nextInt(4) == 0) break; // final statement without a delimiter
            switch (r.nextInt(4)) {
                case 0:
                    script.append(delimiter).append("\n");
                    break;
                case 1:
                    script.append(" ").append(delimiter)
                            .append(TRAILING_COMMENTS[r.nextInt(TRAILING_COMMENTS.length)]).append("\n");
                    break;
                case 2:
                    script.append("\n").append(delimiter).append("\n");
                    break;
                default:
                    script.append(TRAILING_COMMENTS[r.nextInt(TRAILING_COMMENTS.length)]).append("\n")
                            .append(delimiter).append("\n");
                    break;
            }
        }
        String text = script.toString();
        if (r.nextBoolean()) text = text.replace("\n", "\r\n");
        return new Generated(text, expected);
    }

    private static final String[] LEGACY_LITERAL_PARTS = {";", "''", " -- ", "//", "$", "$1", "$x$", "abc", " ", "it''s;"};
    private static final String[] LEGACY_SEPARATORS = {"\n", "   \n", "\t\n", "-- note; don't split\n", "  -- indented\n",
            "// slash comment\n", "    // it's; here\n", "--\n", "//\n"};

    private static String legacyLiteral(Random r, int k) {
        StringBuilder sb = new StringBuilder("'v").append(k);
        int parts = r.nextInt(5);
        for (int i = 0; i < parts; i++) sb.append(LEGACY_LITERAL_PARTS[r.nextInt(LEGACY_LITERAL_PARTS.length)]);
        return sb.append("'").toString();
    }

    private static String indent(Random r) {
        return " ".repeat(r.nextInt(3) * 2);
    }

    /**
     * Builds a script in the legacy domain: single-quoted literals, non-empty dollar blocks,
     * indentation, whole-line comments and blank lines between statements, optional final
     * statement without {@code ;}. Never emits {@code /*}, {@code "}, backticks, {@code --} after
     * code, {@code DELIMITER} lines, comment-like or blank lines inside quoted regions, or empty
     * dollar bodies.
     */
    private static String generateLegacy(Random r, int caseNo) {
        StringBuilder script = new StringBuilder();
        int n = 1 + r.nextInt(6);
        boolean atLineStart = true;
        for (int i = 0; i < n; i++) {
            int k = caseNo * 10 + i;
            if (atLineStart) {
                int seps = r.nextInt(3);
                for (int s = 0; s < seps; s++) script.append(LEGACY_SEPARATORS[r.nextInt(LEGACY_SEPARATORS.length)]);
                script.append(indent(r));
            }
            switch (r.nextInt(5)) {
                case 0:
                    script.append("INSERT INTO t VALUES (").append(k).append(", ").append(legacyLiteral(r, k)).append(")");
                    break;
                case 1:
                    script.append("UPDATE t\n").append(indent(r)).append("  SET a = ").append(legacyLiteral(r, k))
                            .append("\n").append(indent(r)).append(" WHERE id = ").append(k);
                    break;
                case 2:
                    script.append("CREATE FUNCTION f").append(k).append("(integer) RETURNS integer AS $$\n")
                            .append(indent(r)).append("  SELECT $1 + ").append(k).append("; SELECT 'it''s;';\n$$ LANGUAGE sql");
                    break;
                case 3: {
                    String tag = r.nextBoolean() ? "$body$" : "$fn_" + k + "$";
                    script.append("CREATE FUNCTION g").append(k).append("() RETURNS text AS ").append(tag)
                            .append(" SELECT 'x;y' || $1; ").append(tag).append(" LANGUAGE sql");
                    break;
                }
                default:
                    script.append("DELETE FROM t WHERE id = ").append(k).append(" AND a = ").append(legacyLiteral(r, k));
                    break;
            }
            if (i == n - 1 && r.nextInt(3) == 0) break;
            if (r.nextInt(4) == 0 && i < n - 1) {
                script.append("; ");
                atLineStart = false;
            } else {
                script.append(r.nextBoolean() ? ";\n" : ";   \n");
                atLineStart = true;
            }
        }
        return script.toString();
    }

    private static String quote(String s) {
        return "\"" + s.replace("\r", "\\r").replace("\n", "\\n") + "\"";
    }

    private static String quoteAll(List<String> list) {
        List<String> q = new ArrayList<>();
        for (String s : list) q.add(quote(s));
        return q.toString();
    }
}
