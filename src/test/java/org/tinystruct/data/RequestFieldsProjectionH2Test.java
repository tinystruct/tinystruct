package org.tinystruct.data;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.tinystruct.data.annotation.Column;
import org.tinystruct.data.annotation.Id;
import org.tinystruct.data.component.AbstractData;
import org.tinystruct.data.component.Row;
import org.tinystruct.data.component.Table;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.util.concurrent.ConcurrentLinkedQueue;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

/**
 * Integration test: a projection passed to {@code setRequestFields} reaches a real in-memory
 * H2 database intact through {@code AbstractData.findWith}.
 * <p>
 * The test configuration ({@code src/test/resources/application.properties}) binds the
 * {@link AbstractData} repository to SQLite, and that repository is static. As in
 * {@code MySQLServerTest}, the test therefore places a connection in the
 * {@link ConnectionManager} pool, here a real H2 connection instead of a mock. H2 runs in
 * {@code MSSQLServer} mode so it accepts the {@code [table]} quoting of the SQLite dialect,
 * and with {@code DATABASE_TO_UPPER=FALSE} so the alias comes back as written.
 * <p>
 * <b>Validates: Requirements 2.1, 2.2, 2.3</b>
 */
class RequestFieldsProjectionH2Test {

    private static final String URL =
            "jdbc:h2:mem:request_fields_projection;DB_CLOSE_DELAY=-1;MODE=MSSQLServer;DATABASE_TO_UPPER=FALSE";

    @org.tinystruct.data.annotation.Table(name = "verse",
            id = @Id(name = "Id", column = "id", type = "INTEGER"))
    public static final class Verse extends AbstractData {
        @Column(name = "book_id", type = "INTEGER")
        private Integer bookId;
        @Column(name = "chapter_id", type = "INTEGER")
        private Integer chapterId;

        @Override
        public void setData(Row row) {
        }
    }

    private Connection connection;

    @BeforeEach
    void setUp() throws Exception {
        connection = DriverManager.getConnection(URL, "sa", "");
        try (Statement statement = connection.createStatement()) {
            statement.execute("DROP TABLE IF EXISTS verse");
            statement.execute("CREATE TABLE verse (id INTEGER PRIMARY KEY, book_id INTEGER, chapter_id INTEGER)");
            statement.execute("INSERT INTO verse (id, book_id, chapter_id) VALUES "
                    + "(1, 1, 1), (2, 1, 2), (3, 1, 3), (4, 2, 1), (5, 2, 7)");
        }
        clearPool();
        ConnectionManager.getInstance().flush(connection);
    }

    @AfterEach
    void tearDown() throws Exception {
        // Keep the H2 connection out of the shared pool used by later tests.
        clearPool();
        try (Statement statement = connection.createStatement()) {
            statement.execute("DROP TABLE IF EXISTS verse");
        }
        connection.close();
    }

    @Test
    void maxProjectionReturnsTheMaximumInTheAliasField() throws Exception {
        Verse verse = new Verse();
        verse.setRequestFields("max(id) as m");

        Table table = verse.findWith("WHERE id>?", new Object[]{0});

        assertEquals(1, table.size());
        assertEquals(5L, number(table.get(0), "m"));
    }

    @Test
    void bibleOnlineProjectionsReachTheDatabase() throws Exception {
        Verse verse = new Verse();
        verse.setRequestFields("max(chapter_id) as max_chapter");
        Table table = verse.findWith("WHERE book_id=?", new Object[]{1});
        assertEquals(3L, number(table.get(0), "max_chapter"));

        Verse counter = new Verse();
        counter.setRequestFields("count(*) as p");
        table = counter.findWith("WHERE id>?", new Object[]{2});
        assertEquals(3L, number(table.get(0), "p"));

        Verse books = new Verse();
        books.setRequestFields("COUNT(DISTINCT book_id) AS books");
        table = books.findWith("WHERE id>?", new Object[]{0});
        assertEquals(2L, number(table.get(0), "books"));
    }

    private static long number(Row row, String field) {
        assertNotNull(row.get(0).get(field), "Missing field " + field + " in " + row);
        return ((Number) row.get(0).get(field).value()).longValue();
    }

    private static void clearPool() throws Exception {
        java.lang.reflect.Field field = ConnectionManager.class.getDeclaredField("connections");
        field.setAccessible(true);
        ((ConcurrentLinkedQueue<?>) field.get(ConnectionManager.getInstance())).clear();
    }
}
