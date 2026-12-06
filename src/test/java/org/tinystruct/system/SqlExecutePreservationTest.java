package org.tinystruct.system;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.tinystruct.ApplicationContext;
import org.tinystruct.ApplicationException;
import org.tinystruct.application.Context;
import org.tinystruct.data.ConnectionManager;
import org.tinystruct.data.tools.SQLInjectionDetector;
import org.tinystruct.system.annotation.Action;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Random;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Preservation checks for the {@code sql-execute} CLI action (Property 2).
 * <p>
 * Written against the unfixed code (observation first) and re-run after the fix. Inputs stay in
 * the legacy domain: scripts made only of the forms the original splitter handles, statements
 * that succeed and return no result set, and actions that do not throw.
 * <p>
 * The database is a recording Mockito {@link Connection} in the {@link ConnectionManager} pool.
 * Statement k of a run reports update count k from both {@code executeUpdate()} (unfixed code)
 * and {@code execute()} + {@code getUpdateCount()} (fixed code). The original splitter is kept
 * as a test oracle in {@link LegacyScriptSplitter}.
 * <p>
 * The property test uses a seeded {@link Random} (no PBT library in the project), so a failing
 * case can be reproduced from the seed and case number.
 * <p>
 * <b>Validates: Requirements 3.1, 3.2, 3.3, 3.4, 3.5, 3.6</b>
 */
class SqlExecutePreservationTest {

    private static final long SEED = 20240612L;
    private static final int CASES = 300;
    private static final String ROW_VALUE = "row-value-42";
    private static final String NL = System.lineSeparator();

    @TempDir
    Path tempDir;

    private final List<String> prepared = Collections.synchronizedList(new ArrayList<>());
    /** Update count for every statement when >= 0; otherwise statement k reports k. */
    private int fixedCount;

    private Connection connection;
    private PrintStream originalOut;
    private PrintStream originalErr;
    private ByteArrayOutputStream out;
    private ByteArrayOutputStream err;

    @BeforeEach
    void setUp() throws Exception {
        ApplicationManager.install(new Dispatcher(), new Settings());

        prepared.clear();
        fixedCount = -1;
        connection = recordingConnection();
        resetPool();

        originalOut = System.out;
        originalErr = System.err;
        out = new ByteArrayOutputStream();
        err = new ByteArrayOutputStream();
        System.setOut(new PrintStream(out, true, StandardCharsets.UTF_8));
        System.setErr(new PrintStream(err, true, StandardCharsets.UTF_8));
    }

    @AfterEach
    void tearDown() throws Exception {
        System.setOut(originalOut);
        System.setErr(originalErr);
        clearPool();
    }

    // ------------------------------------------------------------------ 3.1, 3.2: generated legacy scripts

    @Test
    void legacyScriptsSplitAndPrintAsBefore() throws Exception {
        Random random = new Random(SEED);
        List<String> counterexamples = new ArrayList<>();
        int failures = 0;
        for (int c = 0; c < CASES; c++) {
            Generated g = generate(random, c);
            String problem = runLegacyCase(g);
            if (problem != null) {
                failures++;
                if (counterexamples.size() < 5) counterexamples.add("case " + c + " (seed " + SEED + "): " + problem);
            }
        }
        assertEquals(0, failures, failures + "/" + CASES + " legacy scripts changed behavior. First counterexamples:\n"
                + String.join("\n", counterexamples));
    }

    @Test
    void concreteLegacyScriptsSplitAndPrintAsBefore() throws Exception {
        String longValue = "x".repeat(120);
        List<Generated> examples = new ArrayList<>();
        examples.add(new Generated(
                "-- header; don't split\n\nINSERT INTO t VALUES ('a;b', 'it''s');\n// note\nDELETE FROM t WHERE a = 'c -- d'\n",
                List.of("INSERT INTO t VALUES ('a;b', 'it''s')", "DELETE FROM t WHERE a = 'c -- d'")));
        examples.add(new Generated(
                "CREATE FUNCTION f(integer) RETURNS integer AS $$\n  SELECT $1 + 1;\n$$ LANGUAGE sql;\n"
                        + "CREATE FUNCTION g() RETURNS text AS $body$ SELECT 'x;y'; $body$ LANGUAGE sql;\n",
                List.of("CREATE FUNCTION f(integer) RETURNS integer AS $$\n  SELECT $1 + 1;\n$$ LANGUAGE sql",
                        "CREATE FUNCTION g() RETURNS text AS $body$ SELECT 'x;y'; $body$ LANGUAGE sql")));
        examples.add(new Generated(
                "UPDATE t\n    SET a = 'http://h/p'\n  WHERE id = 1;\nINSERT INTO t VALUES ('" + longValue + "')",
                List.of("UPDATE t\n    SET a = 'http://h/p'\n  WHERE id = 1", "INSERT INTO t VALUES ('" + longValue + "')")));

        List<String> counterexamples = new ArrayList<>();
        for (Generated g : examples) {
            String problem = runLegacyCase(g);
            if (problem != null) counterexamples.add(problem);
        }
        assertTrue(counterexamples.isEmpty(), "Counterexamples:\n" + String.join("\n", counterexamples));
    }

    // ------------------------------------------------------------------ 3.3: --sql with rows

    @Test
    void sqlWithRowsRunsOnceAndReportsDone() throws Exception {
        fixedCount = 3;
        Context context = new ApplicationContext();
        context.setAttribute("--sql", "UPDATE t SET a=1");

        ApplicationManager.call("sql-execute", context, Action.Mode.CLI);

        assertEquals(List.of("UPDATE t SET a=1"), snapshot());
        assertTrue(out().startsWith("Done!"), "stdout was: '" + out() + "'");
        assertEquals(1, out().split("\\R").length, "Exactly one output line expected: '" + out() + "'");
        assertEquals("", err());
    }

    // ------------------------------------------------------------------ 3.4: injection check stays disabled

    @Test
    void statementsTheDetectorRejectsStillReachTheConnection() throws Exception {
        String dropTable = "DROP TABLE t";
        String commentInString = "INSERT INTO t VALUES ('a -- b')";
        assertThrows(Exception.class, () -> SQLInjectionDetector.checkForUnsafeSQL(dropTable));
        assertThrows(Exception.class, () -> SQLInjectionDetector.checkForUnsafeSQL(commentInString));

        Context context = new ApplicationContext();
        context.setAttribute("--sql", dropTable);
        ApplicationManager.call("sql-execute", context, Action.Mode.CLI);
        assertEquals(List.of(dropTable), snapshot());
        assertTrue(out().startsWith("Done!"), "stdout was: '" + out() + "'");

        Generated script = new Generated(commentInString + ";\n" + dropTable + ";\n", List.of(commentInString, dropTable));
        String problem = runLegacyCase(script);
        assertNull(problem, problem);
    }

    // ------------------------------------------------------------------ 3.5: sql-query unchanged

    @Test
    void sqlQueryStillPrintsRows() throws Exception {
        Context context = new ApplicationContext();
        context.setAttribute("--sql", "SELECT v FROM t");

        ApplicationManager.call("sql-query", context, Action.Mode.CLI);

        assertEquals(List.of("SELECT v FROM t"), snapshot());
        String[] lines = out().split("\\R");
        assertEquals(2, lines.length, "stdout was: '" + out() + "'");
        assertTrue(lines[0].startsWith("|v") && lines[0].endsWith("|"), lines[0]);
        assertEquals("|" + ROW_VALUE + "|", lines[1]);
    }

    // ------------------------------------------------------------------ 3.6: successful actions exit 0

    @Test
    void versionExitsZero() throws Exception {
        Result r = runChild("--version");
        assertEquals(0, r.exitCode, "--version must exit 0. output:\n" + r.output);
        assertTrue(r.output.contains("Dispatcher"), r.output);
    }

    // ================================================================== helpers

    /** Runs one legacy script and returns a description of the mismatch, or null when it behaved as before. */
    private String runLegacyCase(Generated g) throws Exception {
        prepared.clear();
        out.reset();
        err.reset();
        resetPool();

        List<String> oracle = LegacyScriptSplitter.split(g.script);
        if (!oracle.equals(g.expected)) {
            // The generator left the legacy domain: report it instead of hiding it.
            return "generator/oracle mismatch script=" + quote(g.script) + "\n    generator=" + quoteAll(g.expected)
                    + "\n    oracle   =" + quoteAll(oracle);
        }

        Path file = write(g.script);
        String thrown = null;
        try {
            Context context = new ApplicationContext();
            context.setAttribute("--sql-file", file.toString());
            ApplicationManager.call("sql-execute", context, Action.Mode.CLI);
        } catch (ApplicationException e) {
            thrown = e.toString();
        }

        StringBuilder expectedOut = new StringBuilder();
        for (int k = 1; k <= oracle.size(); k++) {
            String statement = oracle.get(k - 1);
            String preview = statement.length() > 100 ? statement.substring(0, 100) + "..." : statement;
            expectedOut.append("Executed (").append(k).append(" row(s) affected): ").append(preview).append(NL);
        }
        expectedOut.append("Script execution completed!").append(NL);

        List<String> actual = snapshot();
        if (thrown == null && actual.equals(oracle) && out().equals(expectedOut.toString()) && err().isEmpty()) {
            return null;
        }
        return "script=" + quote(g.script) + "\n    expected=" + quoteAll(oracle) + "\n    actual  =" + quoteAll(actual)
                + (thrown != null ? "\n    thrown  =" + thrown : "")
                + (out().equals(expectedOut.toString()) ? "" : "\n    stdout  =" + quote(out()) + "\n    wanted  =" + quote(expectedOut.toString()))
                + (err().isEmpty() ? "" : "\n    stderr  =" + quote(err().trim()));
    }

    private Path write(String script) throws IOException {
        Path file = Files.createTempFile(tempDir, "script", ".sql");
        Files.writeString(file, script, StandardCharsets.UTF_8);
        return file;
    }

    private List<String> snapshot() {
        synchronized (prepared) {
            return new ArrayList<>(prepared);
        }
    }

    private String out() {
        return out.toString(StandardCharsets.UTF_8);
    }

    private String err() {
        return err.toString(StandardCharsets.UTF_8);
    }

    private static String quote(String s) {
        return "\"" + s.replace("\r", "\\r").replace("\n", "\\n") + "\"";
    }

    private static String quoteAll(List<String> list) {
        List<String> q = new ArrayList<>();
        for (String s : list) q.add(quote(s));
        return q.toString();
    }

    private void resetPool() throws Exception {
        clearPool();
        ConnectionManager.getInstance().flush(connection);
    }

    private static void clearPool() throws Exception {
        java.lang.reflect.Field field = ConnectionManager.class.getDeclaredField("connections");
        field.setAccessible(true);
        ((ConcurrentLinkedQueue<?>) field.get(ConnectionManager.getInstance())).clear();
    }

    // ------------------------------------------------------------------ recording connection

    private Connection recordingConnection() throws SQLException {
        Connection c = mock(Connection.class);
        when(c.isClosed()).thenReturn(false);
        when(c.getAutoCommit()).thenReturn(true);
        when(c.prepareStatement(anyString(), anyInt(), anyInt())).thenAnswer(inv -> record(inv.getArgument(0)));
        when(c.prepareStatement(anyString(), anyInt())).thenAnswer(inv -> record(inv.getArgument(0)));
        when(c.prepareStatement(anyString())).thenAnswer(inv -> record(inv.getArgument(0)));
        return c;
    }

    private PreparedStatement record(String sql) throws SQLException {
        int index;
        synchronized (prepared) {
            prepared.add(sql);
            index = prepared.size();
        }
        return statementFor(sql, fixedCount >= 0 ? fixedCount : index);
    }

    /** Behaves like a real driver: queries return a result set, everything else an update count. */
    private static PreparedStatement statementFor(String sql, int count) throws SQLException {
        PreparedStatement ps = mock(PreparedStatement.class);
        when(ps.toString()).thenReturn(sql);
        if (sql.trim().toUpperCase().startsWith("SELECT")) {
            ResultSet rs = resultSet();
            when(ps.execute()).thenReturn(true);
            when(ps.getResultSet()).thenReturn(rs);
            when(ps.executeQuery()).thenReturn(rs);
            when(ps.getUpdateCount()).thenReturn(-1);
            when(ps.executeUpdate()).thenThrow(
                    new SQLException("Method is not allowed for a query. Use execute or executeQuery instead of executeUpdate", "90001"));
            return ps;
        }
        when(ps.execute()).thenReturn(false);
        when(ps.getUpdateCount()).thenReturn(count);
        when(ps.executeUpdate()).thenReturn(count);
        when(ps.getResultSet()).thenReturn(null);
        return ps;
    }

    private static ResultSet resultSet() throws SQLException {
        ResultSet rs = mock(ResultSet.class);
        ResultSetMetaData md = mock(ResultSetMetaData.class);
        when(md.getColumnCount()).thenReturn(1);
        when(md.getColumnName(1)).thenReturn("v");
        when(md.getColumnLabel(1)).thenReturn("v");
        when(md.getColumnTypeName(1)).thenReturn("VARCHAR");
        when(md.getColumnType(1)).thenReturn(java.sql.Types.VARCHAR);
        when(rs.getMetaData()).thenReturn(md);
        AtomicInteger rows = new AtomicInteger(1);
        when(rs.next()).thenAnswer(inv -> rows.getAndDecrement() > 0);
        when(rs.getObject(anyInt())).thenReturn(ROW_VALUE);
        when(rs.getString(anyInt())).thenReturn(ROW_VALUE);
        when(rs.getObject(anyString())).thenReturn(ROW_VALUE);
        when(rs.getString(anyString())).thenReturn(ROW_VALUE);
        return rs;
    }

    // ------------------------------------------------------------------ legacy-domain generator

    private static final class Generated {
        final String script;
        final List<String> expected;

        Generated(String script, List<String> expected) {
            this.script = script;
            this.expected = expected;
        }
    }

    /** Fragments allowed inside a single-quoted literal (never at the start of a line). */
    private static final String[] LITERAL_PARTS = {";", "''", " -- ", "//", "$", "$1", "$x$", "abc", " ", "it''s;"};

    /** Lines allowed between statements: blank lines and whole-line comments. */
    private static final String[] SEPARATORS = {"\n", "   \n", "\t\n", "-- note; don't split\n", "  -- indented\n",
            "// slash comment\n", "    // it's; here\n", "--\n", "//\n"};

    private static String literal(Random r, int k) {
        StringBuilder sb = new StringBuilder("'v").append(k);
        int parts = r.nextInt(5);
        for (int i = 0; i < parts; i++) sb.append(LITERAL_PARTS[r.nextInt(LITERAL_PARTS.length)]);
        return sb.append("'").toString();
    }

    private static String indent(Random r) {
        return " ".repeat(r.nextInt(3) * 2);
    }

    /**
     * Builds a legacy-domain script of 1-6 statements together with the statement texts the
     * original splitter produces: lines joined with {@code \n}, indentation kept, trimmed.
     * Never emits block comments, double quotes, backticks, {@code --} after code, DELIMITER
     * lines, comment-like or blank lines inside quoted regions, empty dollar bodies or SELECT
     * as a top-level statement.
     */
    private static Generated generate(Random r, int caseNo) {
        StringBuilder script = new StringBuilder();
        List<String> expected = new ArrayList<>();
        int n = 1 + r.nextInt(6);
        boolean lastWithoutSemicolon = r.nextInt(3) == 0;
        boolean atLineStart = true;
        for (int i = 0; i < n; i++) {
            int k = caseNo * 10 + i;
            if (atLineStart) {
                int seps = r.nextInt(3);
                for (int s = 0; s < seps; s++) script.append(SEPARATORS[r.nextInt(SEPARATORS.length)]);
            }
            String lead = atLineStart ? indent(r) : "";
            String stmt;
            switch (r.nextInt(6)) {
                case 0:
                    stmt = "INSERT INTO t VALUES (" + k + ", " + literal(r, k) + ")";
                    break;
                case 1:
                    stmt = "UPDATE t\n" + indent(r) + "  SET a = " + literal(r, k) + "\n" + indent(r) + " WHERE id = " + k;
                    break;
                case 2:
                    stmt = "CREATE FUNCTION f" + k + "(integer) RETURNS integer AS $$\n" + indent(r)
                            + "  SELECT $1 + " + k + "; SELECT 'it''s;';\n$$ LANGUAGE sql";
                    break;
                case 3: {
                    String tag = r.nextBoolean() ? "$body$" : "$fn_" + k + "$";
                    stmt = "CREATE FUNCTION g" + k + "() RETURNS text AS " + tag + " SELECT 'x;y' || $1; " + tag
                            + " LANGUAGE sql";
                    break;
                }
                case 4:
                    stmt = "INSERT INTO t VALUES ('" + "y".repeat(90 + r.nextInt(40)) + "', " + literal(r, k) + ")";
                    break;
                default:
                    stmt = "DELETE FROM t WHERE id = " + k + " AND a = " + literal(r, k);
                    break;
            }
            script.append(lead).append(stmt);
            expected.add(stmt);

            boolean last = i == n - 1;
            if (last && lastWithoutSemicolon) {
                if (r.nextBoolean()) script.append("\n");
                break;
            }
            switch (r.nextInt(4)) {
                case 0:
                    script.append("; ");
                    atLineStart = last;
                    if (last) script.append("\n");
                    break;
                case 1:
                    script.append(";   \n");
                    atLineStart = true;
                    break;
                default:
                    script.append(";\n");
                    atLineStart = true;
                    break;
            }
        }
        if (script.charAt(script.length() - 1) == '\n' && r.nextBoolean()) script.append(SEPARATORS[r.nextInt(SEPARATORS.length)]);
        return new Generated(script.toString(), expected);
    }

    // ------------------------------------------------------------------ child JVM

    private static final class Result {
        final int exitCode;
        final String output;

        Result(int exitCode, String output) {
            this.exitCode = exitCode;
            this.output = output;
        }
    }

    private Result runChild(String... args) throws Exception {
        List<String> command = new ArrayList<>();
        command.add(System.getProperty("java.home") + File.separator + "bin" + File.separator + "java");
        command.add("-cp");
        command.add(System.getProperty("java.class.path"));
        command.add("-Dtinystruct.agent.files=false");
        command.add("org.tinystruct.system.Dispatcher");
        Collections.addAll(command, args);

        Path workDir = Files.createTempDirectory(tempDir, "child");
        Process process = new ProcessBuilder(command)
                .directory(workDir.toFile())
                .redirectErrorStream(true)
                .start();
        process.getOutputStream().close();
        byte[] output = process.getInputStream().readAllBytes();
        if (!process.waitFor(120, TimeUnit.SECONDS)) {
            process.destroyForcibly();
            fail("Child JVM did not finish: " + String.join(" ", args));
        }
        return new Result(process.exitValue(), new String(output, StandardCharsets.UTF_8));
    }
}
