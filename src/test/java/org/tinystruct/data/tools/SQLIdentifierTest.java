package org.tinystruct.data.tools;

import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class SQLIdentifierTest {

    private static final List<String> COLUMNS = Arrays.asList("id", "title", "created_at");

    @Test
    void plainNamesAreAllowed() {
        assertEquals("created_at", SQLIdentifier.requireName("created_at"));
        assertTrue(SQLIdentifier.isName("_x$1"));
    }

    @Test
    void namesWithSqlAreRejected() {
        for (String bad : new String[]{"", " id", "1id", "id;", "id--", "id DESC", "a.b", "id)", "na'me", null}) {
            assertThrows(IllegalArgumentException.class, () -> SQLIdentifier.requireName(bad), String.valueOf(bad));
        }
    }

    @Test
    void tablesMayBeQuotedAndSchemaQualified() {
        for (String ok : new String[]{"users", "`users`", "[users]", "\"users\"", "`public`.`profiles`", "[dbo].[x]", "\"s\".\"t\""}) {
            assertEquals(ok, SQLIdentifier.requireTable(ok));
        }
        for (String bad : new String[]{"users;DROP TABLE x", "a.b.c", "`us`ers`", "[x]]", "users WHERE 1=1", "users--", ""}) {
            assertThrows(IllegalArgumentException.class, () -> SQLIdentifier.requireTable(bad), bad);
        }
    }

    @Test
    void columnsMustBeMapped() {
        assertEquals("title", SQLIdentifier.requireColumn(" TITLE ", COLUMNS));
        assertThrows(IllegalArgumentException.class, () -> SQLIdentifier.requireColumn("password", COLUMNS));
        assertThrows(IllegalArgumentException.class, () -> SQLIdentifier.requireColumn("title; DROP TABLE x", COLUMNS));
    }

    @Test
    void orderTermsAllowOnlyColumnAndDirection() {
        assertEquals("created_at DESC", SQLIdentifier.requireOrderTerm("created_at desc", COLUMNS));
        assertEquals("title", SQLIdentifier.requireOrderTerm(" title ", COLUMNS));
        assertEquals("anything ASC", SQLIdentifier.requireOrderTerm("anything asc", null));
        for (String bad : new String[]{"title DESC, (SELECT 1)", "title; DROP TABLE x", "title sideways",
                "(CASE WHEN 1=1 THEN id END)", "title DESC LIMIT 1", ""}) {
            assertThrows(IllegalArgumentException.class, () -> SQLIdentifier.requireOrderTerm(bad, COLUMNS), bad);
        }
    }
}