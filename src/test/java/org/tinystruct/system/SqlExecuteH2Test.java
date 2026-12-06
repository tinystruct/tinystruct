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
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ConcurrentLinkedQueue;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Integration test: {@code sql-execute --sql-file} against a real in-memory H2 database.
 * <p>
 * The test configuration binds the database to SQLite, so, as in
 * {@code RequestFieldsProjectionH2Test}, a real H2 connection is placed in the
 * {@link ConnectionManager} pool. {@code DATABASE_TO_UPPER=FALSE} keeps column names as written
 * so the printed table header is predictable.
 * <p>
 * <b>Validates: Requirements 2.1, 2.2, 2.4, 2.5, 2.6</b>
 */
class SqlExecuteH2Test {

    private static final String URL = "jdbc:h2:mem:sql_execute_h2;DB_CLOSE_DELAY=-1;DATABASE_TO_UPPER=FALSE";
    private static final String NL = System.lineSeparator();

    @TempDir
    Path tempDir;

    private Connection connection;
    private PrintStream originalOut;
    private PrintStream originalErr;
    private ByteArrayOutputStream out;

    @BeforeEach
    void setUp() throws Exception {
        ApplicationManager.install(new Dispatcher(), new Settings());
        connection = DriverManager.getConnection(URL, "sa", "");
        try (Statement statement = connection.createStatement()) {
            statement.execute("DROP TABLE IF EXISTS item");
            statement.execute("DROP TABLE IF EXISTS missing_table");
        }
        clearPool();
        ConnectionManager.getInstance().flush(connection);

        originalOut = System.out;
        originalErr = System.err;
        out = new ByteArrayOutputStream();
        System.setOut(new PrintStream(out, true, StandardCharsets.UTF_8));
        System.setErr(new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8));
    }

    @AfterEach
    void tearDown() throws Exception {
        System.setOut(originalOut);
        System.setErr(originalErr);
        clearPool();
        try (Statement statement = connection.createStatement()) {
            statement.execute("DROP TABLE IF EXISTS item");
        }
        connection.close();
    }

    @Test
    void mixedScriptEndingInSelectCreatesRowsAndPrintsThem() throws Exception {
        String script = "/* Seed script; it's a header */\n"
                + "CREATE TABLE item (id INT PRIMARY KEY, name VARCHAR(100)); -- table; don't split\n"
                + "\n"
                + "INSERT INTO item VALUES (1, 'semi;colon'); -- first row\n"
                + "INSERT INTO item VALUES (2, 'it''s');\n"
                + "-- whole-line comment; it's skipped\n"
                + "INSERT INTO item /* inline; 'comment */ VALUES (3, 'a -- b');\n"
                + "SELECT id, name FROM item ORDER BY id;\n";

        run(script);

        assertEquals(List.of("1:semi;colon", "2:it's", "3:a -- b"), rows());

        String expected = "Executed (0 row(s) affected): /* Seed script; it's a header */\n"
                + "CREATE TABLE item (id INT PRIMARY KEY, name VARCHAR(100))" + NL
                + "Executed (1 row(s) affected): INSERT INTO item VALUES (1, 'semi;colon')" + NL
                + "Executed (1 row(s) affected): INSERT INTO item VALUES (2, 'it''s')" + NL
                + "Executed (1 row(s) affected): INSERT INTO item /* inline; 'comment */ VALUES (3, 'a -- b')" + NL
                + "|id|name      |" + NL
                + "|1 |semi;colon|" + NL
                + "|2 |it's      |" + NL
                + "|3 |a -- b    |" + NL
                + "Executed (3 row(s) returned): SELECT id, name FROM item ORDER BY id" + NL
                + "Script execution completed!" + NL;
        assertEquals(expected, out.toString(StandardCharsets.UTF_8));
    }

    @Test
    void failingThirdStatementStopsTheScriptAndKeepsEarlierRows() throws Exception {
        try (Statement statement = connection.createStatement()) {
            statement.execute("CREATE TABLE item (id INT PRIMARY KEY, name VARCHAR(100))");
        }
        String script = "INSERT INTO item VALUES (1, 'a');\n"
                + "INSERT INTO item VALUES (2, 'b');\n"
                + "INSERT INTO missing_table VALUES (3, 'c');\n"
                + "INSERT INTO item VALUES (4, 'd');\n";

        ApplicationException e = assertThrows(ApplicationException.class, () -> run(script));

        String message = fullMessage(e);
        assertTrue(message.contains("Statement 3 failed"), message);
        assertTrue(message.contains("INSERT INTO missing_table VALUES (3, 'c')"), "preview expected: " + message);
        assertTrue(message.toLowerCase().contains("missing_table"), "driver message expected: " + message);
        assertEquals(List.of("1:a", "2:b"), rows(), "Statements 1 and 2 stay committed, statement 4 never runs");
        assertFalse(out.toString(StandardCharsets.UTF_8).contains("Script execution completed!"));
    }

    private void run(String script) throws Exception {
        Path file = Files.createTempFile(tempDir, "script", ".sql");
        Files.writeString(file, script, StandardCharsets.UTF_8);
        Context context = new ApplicationContext();
        context.setAttribute("--sql-file", file.toString());
        ApplicationManager.call("sql-execute", context, Action.Mode.CLI);
    }

    private List<String> rows() throws Exception {
        List<String> rows = new ArrayList<>();
        try (Connection check = DriverManager.getConnection(URL, "sa", "");
             Statement statement = check.createStatement();
             ResultSet rs = statement.executeQuery("SELECT id, name FROM item ORDER BY id")) {
            while (rs.next()) rows.add(rs.getInt(1) + ":" + rs.getString(2));
        }
        return rows;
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
}
