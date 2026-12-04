package org.tinystruct.data;

import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class DatabaseOperatorResourceTest {

    @Test
    void closeClosesEveryStatementItCreated() throws Exception {
        Connection connection = mock(Connection.class);
        PreparedStatement first = mock(PreparedStatement.class);
        PreparedStatement second = mock(PreparedStatement.class);
        when(connection.prepareStatement(anyString())).thenReturn(first);
        when(connection.prepareStatement(anyString(), anyInt(), anyInt())).thenReturn(second);

        DatabaseOperator operator = new DatabaseOperator(connection);
        // Repositories run these directly (ps.executeUpdate()) and never close them.
        operator.preparedStatement("UPDATE t SET a=? WHERE id=?", new Object[]{1, 2});
        operator.createPreparedStatement("SELECT a FROM t", false);
        operator.close();

        verify(first).close();
        verify(second).close();
    }

    @Test
    void retryFailureKeepsTheRootCause() throws Exception {
        Connection connection = mock(Connection.class);
        PreparedStatement statement = mock(PreparedStatement.class);
        SQLException linkFailure = new SQLException("link down", "08S01");
        when(statement.executeQuery()).thenThrow(linkFailure);

        DatabaseOperator operator = new DatabaseOperator(connection);
        org.tinystruct.ApplicationException e = assertThrows(org.tinystruct.ApplicationException.class,
                () -> operator.executeQuery(statement));
        assertSame(linkFailure, e.getCause());
    }

    @Test
    void nullSqlStateDoesNotThrowNullPointerException() throws Exception {
        Connection connection = mock(Connection.class);
        PreparedStatement statement = mock(PreparedStatement.class);
        when(statement.executeQuery()).thenThrow(new SQLException("no state"));

        DatabaseOperator operator = new DatabaseOperator(connection);
        org.tinystruct.ApplicationException e = assertThrows(org.tinystruct.ApplicationException.class,
                () -> operator.executeQuery(statement));
        assertEquals("no state", e.getMessage());
    }
}