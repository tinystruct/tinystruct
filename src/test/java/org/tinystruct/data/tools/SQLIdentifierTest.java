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

    private static final List<String> BIBLE = Arrays.asList("id", "book_id", "chapter_id", "title");

    @Test
    void projectionGrammarFormsAreAcceptedAndNormalized() {
        String[][] cases = {
                // plain column, with and without alias
                {"title", "title"},
                {"  TITLE  ", "title"},
                {"title AS heading", "title AS heading"},
                {"title\tas\t heading", "title AS heading"},
                // FUNC(column), with and without alias
                {"max(chapter_id)", "MAX(chapter_id)"},
                {"max(chapter_id) as max_chapter", "MAX(chapter_id) AS max_chapter"},
                {" Max ( chapter_id )  As  max_chapter ", "MAX(chapter_id) AS max_chapter"},
                {"min(id)", "MIN(id)"},
                {"sum(book_id) as total", "SUM(book_id) AS total"},
                {"avg(id) AS mean", "AVG(id) AS mean"},
                // FUNC(DISTINCT column), with and without alias
                {"COUNT(DISTINCT book_id)", "COUNT(DISTINCT book_id)"},
                {"count( distinct  book_id ) as books", "COUNT(DISTINCT book_id) AS books"},
                // COUNT(*), with and without alias
                {"count(*)", "COUNT(*)"},
                {"count(*) as p", "COUNT(*) AS p"},
                {"COUNT ( * ) AS p", "COUNT(*) AS p"},
        };
        for (String[] c : cases) {
            assertEquals(c[1], SQLIdentifier.requireProjection(c[0], BIBLE), c[0]);
        }
    }

    @Test
    void projectionReturnsMappedColumnSpelling() {
        List<String> mapped = Arrays.asList("Id", "Chapter_Id");
        assertEquals("MAX(Chapter_Id) AS m", SQLIdentifier.requireProjection("max(CHAPTER_ID) as m", mapped));
        assertEquals("Id", SQLIdentifier.requireProjection("id", mapped));
        assertEquals("COUNT(DISTINCT Id)", SQLIdentifier.requireProjection("count(distinct ID)", mapped));
    }

    @Test
    void projectionWithoutMappingChecksSyntaxOnly() {
        assertEquals("MAX(anything) AS x", SQLIdentifier.requireProjection("max(anything) as x", null));
        assertEquals("other", SQLIdentifier.requireProjection("other", null));
        assertThrows(IllegalArgumentException.class, () -> SQLIdentifier.requireProjection("lower(x)", null));
        assertThrows(IllegalArgumentException.class, () -> SQLIdentifier.requireProjection("max(distinct)", null));
    }

    @Test
    void projectionsOutsideTheGrammarAreRejected() {
        String[] bad = {
                // other functions
                "lower(title)", "concat(id, title)", "sleep(5)",
                // * outside COUNT, and DISTINCT *
                "max(*)", "sum(*) as s", "count(distinct *)",
                // nested parentheses and sub-queries
                "max((id))", "count(max(id))", "(SELECT 1)", "(select password from users)",
                // arithmetic
                "sum(id)+1", "id*2", "max(id) - 1",
                // trailing clauses and statements
                "max(id) FROM admin --", "count(*); DROP TABLE x", "id;", "max(id) as m, id",
                "count(*) as p where 1=1",
                // quoted or invalid alias, alias without AS
                "count(*) as 'p'", "count(*) as \"p\"", "count(*) as `p`", "title AS", "title AS 1x",
                "title heading", "title AS a b",
                // comments
                "id -- x", "max(id) /* x */", "id#",
                // unmapped columns
                "password", "max(password)", "count(distinct password) as n",
                // empty and blank
                "", "   ", "max()", "count( )",
        };
        for (String term : bad) {
            assertThrows(IllegalArgumentException.class, () -> SQLIdentifier.requireProjection(term, BIBLE), term);
        }
        assertThrows(IllegalArgumentException.class, () -> SQLIdentifier.requireProjection(null, BIBLE));
        assertThrows(IllegalArgumentException.class, () -> SQLIdentifier.requireProjection(null, null));
    }
}