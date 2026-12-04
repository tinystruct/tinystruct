package org.tinystruct.data.component;

import org.junit.jupiter.api.Test;
import org.tinystruct.data.annotation.Column;
import org.tinystruct.data.annotation.Id;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Caller-supplied identifiers on AbstractData must be columns of the mapped class (OWASP allow-list).
 */
class AbstractDataIdentifierTest {

    @org.tinystruct.data.annotation.Table(name = "articles",
            id = @Id(name = "Id", column = "id", type = "INTEGER", autoIncrement = true))
    static final class Article extends AbstractData {
        @Column(name = "title", type = "VARCHAR", length = 255)
        private String title;
        @Column(name = "created_at", type = "DATETIME")
        private String createdAt;

        @Override
        public void setData(Row row) {
        }
    }

    @Test
    void mappedColumnsAreAccepted() {
        Article article = new Article();
        assertDoesNotThrow(() -> article.setRequestFields("id, TITLE"));
        assertDoesNotThrow(() -> article.setRequestFields("*"));
        assertDoesNotThrow(() -> article.orderBy(new String[]{"created_at desc", "title"}));
    }

    @Test
    void unmappedOrUnsafeIdentifiersAreRejected() {
        Article article = new Article();
        assertThrows(IllegalArgumentException.class, () -> article.setRequestFields("title, password"));
        assertThrows(IllegalArgumentException.class, () -> article.setRequestFields("title FROM admin --"));
        assertThrows(IllegalArgumentException.class, () -> article.orderBy(new String[]{"title; DROP TABLE articles"}));
        assertThrows(IllegalArgumentException.class, () -> article.orderBy(new String[]{"(SELECT 1)"}));
        // Rejected before any SQL is built, so no database is touched.
        assertThrows(IllegalArgumentException.class, () -> article.findOneByKey("id=1 OR 1", "x"));
        assertThrows(IllegalArgumentException.class, () -> article.setTableName("articles; DROP TABLE articles"));
    }
}