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
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Random;
import java.util.concurrent.ConcurrentLinkedQueue;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Fail-fast property for {@code sql-execute}: for a script of L statements whose statement n
 * fails (1 &lt;= n &lt;= L), exactly statements 1..n are prepared and the error names
 * {@code Statement n failed}.
 * <p>
 * Uses a recording Mockito {@link Connection} in the {@link ConnectionManager} pool and a seeded
 * {@link Random} (no PBT library in the project), so a failing case can be reproduced from the
 * seed and case number.
 * <p>
 * <b>Validates: Requirements 2.1, 2.2</b>
 */
class SqlExecuteFailFastPropertyTest {

    private static final long SEED = 20240615L;
    private static final int CASES = 200;

    @TempDir
    Path tempDir;

    private final List<String> prepared = Collections.synchronizedList(new ArrayList<>());
    private int failingIndex;
    private Connection connection;
    private PrintStream originalOut;
    private PrintStream originalErr;

    @BeforeEach
    void setUp() throws Exception {
        ApplicationManager.install(new Dispatcher(), new Settings());
        connection = recordingConnection();
        originalOut = System.out;
        originalErr = System.err;
        System.setOut(new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8));
        System.setErr(new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8));
    }

    @AfterEach
    void tearDown() throws Exception {
        System.setOut(originalOut);
        System.setErr(originalErr);
        clearPool();
    }

    @Test
    void scriptStopsAtTheFailingStatementAndNamesIt() throws Exception {
        Random random = new Random(SEED);
        List<String> counterexamples = new ArrayList<>();
        int failures = 0;
        for (int c = 0; c < CASES; c++) {
            int length = 1 + random.nextInt(12);
            int n = 1 + random.nextInt(length);

            List<String> statements = new ArrayList<>();
            StringBuilder script = new StringBuilder();
            for (int k = 1; k <= length; k++) {
                String s = random.nextBoolean()
                        ? "INSERT INTO t VALUES (" + k + ", 'v;" + c + "')"
                        : "UPDATE t SET a = " + k + " WHERE b = 'it''s'";
                statements.add(s);
                script.append(s).append(";").append(random.nextBoolean() ? " -- step " + k : "").append("\n");
            }

            prepared.clear();
            failingIndex = n;
            clearPool();
            ConnectionManager.getInstance().flush(connection);
            Path file = Files.createTempFile(tempDir, "script", ".sql");
            Files.writeString(file, script.toString(), StandardCharsets.UTF_8);

            String message = null;
            try {
                Context context = new ApplicationContext();
                context.setAttribute("--sql-file", file.toString());
                ApplicationManager.call("sql-execute", context, Action.Mode.CLI);
            } catch (ApplicationException e) {
                message = fullMessage(e);
            }

            List<String> actual;
            synchronized (prepared) {
                actual = new ArrayList<>(prepared);
            }
            boolean ok = message != null && message.contains("Statement " + n + " failed")
                    && actual.equals(statements.subList(0, n));
            if (!ok) {
                failures++;
                if (counterexamples.size() < 5) {
                    counterexamples.add("case " + c + " (seed " + SEED + "): L=" + length + " n=" + n
                            + "\n    prepared=" + actual + "\n    message =" + message);
                }
            }
        }
        assertEquals(0, failures, failures + "/" + CASES + " cases did not fail fast:\n"
                + String.join("\n", counterexamples));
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

    private static void clearPool() throws Exception {
        java.lang.reflect.Field field = ConnectionManager.class.getDeclaredField("connections");
        field.setAccessible(true);
        ((ConcurrentLinkedQueue<?>) field.get(ConnectionManager.getInstance())).clear();
    }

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
        PreparedStatement ps = mock(PreparedStatement.class);
        if (index == failingIndex) {
            SQLException failure = new SQLException("simulated failure", "42000");
            when(ps.execute()).thenThrow(failure);
            when(ps.executeUpdate()).thenThrow(failure);
        } else {
            when(ps.execute()).thenReturn(false);
            when(ps.getUpdateCount()).thenReturn(1);
            when(ps.executeUpdate()).thenReturn(1);
        }
        return ps;
    }
}
