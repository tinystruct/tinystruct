package org.tinystruct.system;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.tinystruct.ApplicationContext;
import org.tinystruct.ApplicationException;
import org.tinystruct.application.Context;
import org.tinystruct.data.ConnectionManager;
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
 * Bug condition exploration for the {@code sql-execute} CLI action (Property 1).
 * <p>
 * Every assertion encodes the expected (fixed) behavior. On the unfixed code these tests are
 * expected to fail: failures are swallowed, {@code SELECT} goes through {@code executeUpdate},
 * the splitter misreads block comments, trailing comments, quoted identifiers and
 * {@code DELIMITER} blocks, {@code --sql} is silent for zero rows, and the process exits 0.
 * <p>
 * The database is a recording Mockito {@link Connection} placed in the {@link ConnectionManager}
 * pool. Its statements behave like a real driver: a {@code SELECT} returns a result set from
 * {@code execute()} and throws from {@code executeUpdate()}.
 * <p>
 * The property test uses a seeded {@link Random} (no PBT library in the project), so a failing
 * case can be reproduced from the seed and case number.
 * <p>
 * <b>Validates: Requirements 1.1, 1.2, 1.3, 1.4, 1.5, 1.6, 1.7, 1.8, 1.9, 1.10</b>
 */
class SqlExecuteBugConditionTest {

    private static final long SEED = 20240611L;
    private static final int CASES = 300;
    private static final String ROW_VALUE = "row-value-42";

    @TempDir
    Path tempDir;

    private final List<String> prepared = Collections.synchronizedList(new ArrayList<>());
    /** 1-based index of the statement that throws, or 0 for none. */
    private int failingIndex;
    /** Update count reported for non-query statements. */
    private int updateCount;

    private Connection connection;
    private PrintStream originalOut;
    private PrintStream originalErr;
    private ByteArrayOutputStream out;
    private ByteArrayOutputStream err;

    @BeforeEach
    void setUp() throws Exception {
        ApplicationManager.install(new Dispatcher(), new Settings());

        prepared.clear();
        failingIndex = 0;
        updateCount = 0;
        connection = recordingConnection();
        clearPool();
        ConnectionManager.getInstance().flush(connection);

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

    // ------------------------------------------------------------------ failures (1.1, 1.2)

    @Test
    void failingStatementStopsTheScriptAndIsNamed() throws Exception {
        failingIndex = 2;
        Path script = write("INSERT INTO t VALUES (1);\nINSERT INTO missing VALUES (2);\nINSERT INTO t VALUES (3);\n");

        ApplicationException e = assertThrows(ApplicationException.class, () -> runFile(script),
                "A failing statement must surface as an ApplicationException. stderr was: " + err());

        assertTrue(fullMessage(e).contains("Statement 2"), "Error must name statement 2: " + fullMessage(e));
        assertEquals(List.of("INSERT INTO t VALUES (1)", "INSERT INTO missing VALUES (2)"), snapshot(),
                "Statement 3 must never be prepared");
    }

    // ------------------------------------------------------------------ result sets (1.4)

    @Test
    void selectInScriptPrintsRowsAndRowCount() throws Exception {
        Path script = write("CREATE TABLE t (id INT);\nSELECT * FROM t;\n");

        assertDoesNotThrow(() -> runFile(script));

        assertEquals(List.of("CREATE TABLE t (id INT)", "SELECT * FROM t"), snapshot());
        assertTrue(out().contains(ROW_VALUE), "SELECT rows must be printed. stdout: " + out() + " stderr: " + err());
        assertTrue(out().contains("row(s) returned"), "Row count must be printed. stdout: " + out() + " stderr: " + err());
    }

    // ------------------------------------------------------------------ --sql zero rows (1.9)

    @Test
    void sqlWithZeroRowsReportsSuccess() throws Exception {
        updateCount = 0;
        Context context = new ApplicationContext();
        context.setAttribute("--sql", "CREATE TABLE t (id INT)");

        ApplicationManager.call("sql-execute", context, Action.Mode.CLI);

        assertEquals(List.of("CREATE TABLE t (id INT)"), snapshot());
        assertTrue(out().contains("Done! (0 row(s) affected)"), "stdout was: '" + out() + "'");
    }

    // ------------------------------------------------------------------ dollar edge case

    @Test
    void emptyDollarBodyIsClosed() throws Exception {
        Path script = write("SELECT $$$$; SELECT 1;\n");

        assertDoesNotThrow(() -> runFile(script));

        assertEquals(List.of("SELECT $$$$", "SELECT 1"), snapshot(), "stderr: " + err());
    }

    // ------------------------------------------------------------------ concrete splitter examples (1.5 - 1.8, 1.10)

    @Test
    void concreteExamplesFromTheDesignSplitCorrectly() throws Exception {
        List<String[]> examples = new ArrayList<>();
        examples.add(new String[]{"/* it's; a header */ CREATE TABLE a (id INT);\nINSERT INTO a VALUES (1);\n",
                "/* it's; a header */ CREATE TABLE a (id INT)", "INSERT INTO a VALUES (1)"});
        examples.add(new String[]{"INSERT INTO t VALUES (1); -- don't split\nINSERT INTO t VALUES (2);\n",
                "INSERT INTO t VALUES (1)", "INSERT INTO t VALUES (2)"});
        examples.add(new String[]{"SELECT `a;b`, \"it's\" FROM t;\n",
                "SELECT `a;b`, \"it's\" FROM t"});
        examples.add(new String[]{"DELIMITER //\nCREATE PROCEDURE p() BEGIN SELECT 1; SELECT 2; END //\nDELIMITER ;\n",
                "CREATE PROCEDURE p() BEGIN SELECT 1; SELECT 2; END"});
        examples.add(new String[]{"INSERT INTO t VALUES ('line;\n-- not a comment\n\nend');\n",
                "INSERT INTO t VALUES ('line;\n-- not a comment\n\nend')"});
        examples.add(new String[]{"INSERT INTO t VALUES ('a -- b');\n", "INSERT INTO t VALUES ('a -- b')"});
        examples.add(new String[]{"INSERT INTO t VALUES ('it''s; fine');\n", "INSERT INTO t VALUES ('it''s; fine')"});

        List<String> counterexamples = new ArrayList<>();
        for (String[] example : examples) {
            List<String> expected = List.of(example).subList(1, example.length);
            String problem = runScriptCase(example[0], expected);
            if (problem != null) counterexamples.add(problem);
        }
        assertTrue(counterexamples.isEmpty(), "Counterexamples:\n" + String.join("\n", counterexamples));
    }

    // ------------------------------------------------------------------ generated scripts (property)

    @Test
    void generatedScriptsWithNewLexicalFormsSplitCorrectly() throws Exception {
        Random random = new Random(SEED);
        List<String> counterexamples = new ArrayList<>();
        int failures = 0;
        for (int c = 0; c < CASES; c++) {
            Generated g = generate(random, c);
            String problem = runScriptCase(g.script, g.expected);
            if (problem != null) {
                failures++;
                if (counterexamples.size() < 5) counterexamples.add("case " + c + " (seed " + SEED + "): " + problem);
            }
        }
        assertEquals(0, failures, failures + "/" + CASES + " generated scripts mis-split. First counterexamples:\n"
                + String.join("\n", counterexamples));
    }

    // ------------------------------------------------------------------ exit status (1.1, 1.3)

    @Test
    void missingScriptFileExitsNonZero() throws Exception {
        String missing = tempDir.resolve("nope.sql").toString();
        Result r = runChild("sql-execute", "--sql-file", missing);
        assertNotEquals(0, r.exitCode, "Missing script file must exit non-zero. output:\n" + r.output);
    }

    @Test
    void noArgumentsExitsNonZero() throws Exception {
        Result r = runChild("sql-execute");
        assertNotEquals(0, r.exitCode, "sql-execute without --sql/--sql-file must exit non-zero. output:\n" + r.output);
    }

    // ================================================================== helpers

    /** Runs one script and returns a description of the mismatch, or null when it behaved as expected. */
    private String runScriptCase(String script, List<String> expected) throws Exception {
        prepared.clear();
        out.reset();
        err.reset();
        clearPool();
        ConnectionManager.getInstance().flush(connection);
        Path file = write(script);
        String thrown = null;
        try {
            runFile(file);
        } catch (ApplicationException e) {
            thrown = fullMessage(e);
        }
        List<String> actual = snapshot();
        if (thrown == null && actual.equals(expected) && err().isEmpty()) return null;
        return "script=" + quote(script) + "\n    expected=" + quoteAll(expected) + "\n    actual  =" + quoteAll(actual)
                + (thrown != null ? "\n    thrown  =" + thrown : "")
                + (err().isEmpty() ? "" : "\n    stderr  =" + quote(err().trim()));
    }

    private void runFile(Path file) throws ApplicationException {
        Context context = new ApplicationContext();
        context.setAttribute("--sql-file", file.toString());
        ApplicationManager.call("sql-execute", context, Action.Mode.CLI);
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

    private static String fullMessage(Throwable t) {
        StringBuilder sb = new StringBuilder();
        for (Throwable x = t; x != null; x = x.getCause()) {
            if (sb.length() > 0) sb.append(" <- ");
            sb.append(x.getMessage());
            if (x.getCause() == x) break;
        }
        return sb.toString();
    }

    private static String quote(String s) {
        return "\"" + s.replace("\r", "\\r").replace("\n", "\\n") + "\"";
    }

    private static String quoteAll(List<String> list) {
        List<String> q = new ArrayList<>();
        for (String s : list) q.add(quote(s));
        return q.toString();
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
        when(c.prepareStatement(anyString(), anyInt(), anyInt())).thenAnswer(inv -> {
            String sql = inv.getArgument(0);
            int index;
            synchronized (prepared) {
                prepared.add(sql);
                index = prepared.size();
            }
            return statementFor(sql, index);
        });
        when(c.prepareStatement(anyString(), anyInt())).thenAnswer(inv -> {
            String sql = inv.getArgument(0);
            int index;
            synchronized (prepared) {
                prepared.add(sql);
                index = prepared.size();
            }
            return statementFor(sql, index);
        });
        return c;
    }

    private PreparedStatement statementFor(String sql, int index) throws SQLException {
        PreparedStatement ps = mock(PreparedStatement.class);
        when(ps.toString()).thenReturn(sql);
        if (index == failingIndex) {
            SQLException failure = new SQLException("Table \"MISSING\" not found", "42S02");
            when(ps.execute()).thenThrow(failure);
            when(ps.executeUpdate()).thenThrow(failure);
            when(ps.executeQuery()).thenThrow(failure);
            return ps;
        }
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
        when(ps.getUpdateCount()).thenReturn(updateCount);
        when(ps.executeUpdate()).thenReturn(updateCount);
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

    // ------------------------------------------------------------------ generator

    private static final class Generated {
        final String script;
        final List<String> expected;

        Generated(String script, List<String> expected) {
            this.script = script;
            this.expected = expected;
        }
    }

    /**
     * Builds a script of 1-5 statements; at least one uses a form from {@code hasNewLexicalForm}.
     * No generated top-level statement is a {@code SELECT}, so the splitter is checked on its own.
     */
    private static Generated generate(Random r, int caseNo) {
        StringBuilder script = new StringBuilder();
        List<String> expected = new ArrayList<>();
        int n = 1 + r.nextInt(5);
        int forced = r.nextInt(n);
        for (int i = 0; i < n; i++) {
            int k = caseNo * 10 + i;
            if (r.nextInt(3) == 0) script.append(r.nextBoolean() ? "\n" : "-- section " + k + "\n");
            int kind = i == forced ? 1 + r.nextInt(8) : r.nextInt(9);
            switch (kind) {
                case 0: { // plain statement
                    String s = "INSERT INTO t VALUES (" + k + ")";
                    script.append(s).append(";\n");
                    expected.add(s);
                    break;
                }
                case 1: { // block comment with ; and '
                    String s = "/* it's; note " + k + " */ INSERT INTO t VALUES (" + k + ")";
                    if (r.nextBoolean()) s = "INSERT /* don't; " + k + " */ INTO t VALUES (" + k + ")";
                    script.append(s).append(";\n");
                    expected.add(s);
                    break;
                }
                case 2: { // trailing -- comment after the terminator
                    String s = "INSERT INTO t VALUES (" + k + ")";
                    script.append(s).append("; -- it's; done ").append(k).append("\n");
                    expected.add(s);
                    break;
                }
                case 3: { // trailing -- comment before the terminator line
                    String s = "UPDATE t SET a = " + k;
                    script.append(s).append(" -- don't; stop\n;\n");
                    expected.add(s);
                    break;
                }
                case 4: { // double-quoted identifier with ; and '
                    String s = "INSERT INTO \"we;ird'" + k + "\" VALUES (" + k + ")";
                    script.append(s).append(";\n");
                    expected.add(s);
                    break;
                }
                case 5: { // backtick identifier with ; and '
                    String s = "INSERT INTO `a;b'" + k + "` VALUES (" + k + ")";
                    script.append(s).append(";\n");
                    expected.add(s);
                    break;
                }
                case 6: { // DELIMITER // procedure
                    String body;
                    if (r.nextBoolean()) {
                        body = "CREATE PROCEDURE p" + k + "() BEGIN INSERT INTO t VALUES (1); INSERT INTO t VALUES (2); END";
                    } else {
                        body = "CREATE PROCEDURE p" + k + "()\nBEGIN\n  INSERT INTO t VALUES (1);\n  UPDATE t SET a = 2;\nEND";
                    }
                    script.append("DELIMITER //\n").append(body).append(r.nextBoolean() ? " //\n" : "\n//\n")
                            .append("DELIMITER ;\n");
                    expected.add(body);
                    break;
                }
                case 7: { // DELIMITER $$ trigger
                    String body = "CREATE TRIGGER tr" + k + " BEFORE INSERT ON t FOR EACH ROW BEGIN SET NEW.a = 1; SET NEW.b = 'x;y'; END";
                    script.append("DELIMITER $$\n").append(body).append("$$\nDELIMITER ;\n");
                    expected.add(body);
                    break;
                }
                default: { // multi-line string with lines starting -- or //, and a blank line
                    String s = "INSERT INTO t VALUES ('first;" + k + "\n-- not a comment\n// nor this\n\nlast')";
                    script.append(s).append(";\n");
                    expected.add(s);
                    break;
                }
            }
        }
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
