package org.tinystruct.data.repository;

import org.junit.jupiter.api.Test;
import org.tinystruct.data.component.Field;
import org.tinystruct.data.component.FieldInfo;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class SQLServerInsertTest {

    private static FieldInfo field(String name, String column, Object value, boolean increment) {
        FieldInfo info = new FieldInfo();
        info.append("name", name);
        info.append("column", column);
        info.append("type", "varchar");
        info.append("increment", String.valueOf(increment));
        info.set("value", value);
        return info;
    }

    @Test
    void insertIsParameterizedAndSkipsAutoIncrement() {
        Field fields = new Field();
        fields.append("Id", field("Id", "id", null, true));
        fields.append("title", field("title", "title", "O'Brien'); DROP TABLE x; --", false));

        List<FieldInfo> columns = SQLServer.insertColumns(fields);
        String sql = SQLServer.insertSql("article", columns);

        assertEquals(1, columns.size());
        assertEquals("INSERT INTO [article] ([title]) VALUES(?)", sql);
        // The value never reaches the SQL text; it is bound as a parameter.
        assertFalse(sql.contains("O'Brien"));
    }

    @Test
    void bracketsInIdentifiersAreStripped() {
        Field fields = new Field();
        fields.append("name", field("name", "na]me", "v", false));
        String sql = SQLServer.insertSql("[dbo_users]", SQLServer.insertColumns(fields));
        assertEquals("INSERT INTO [dbo_users] ([name]) VALUES(?)", sql);
    }
}