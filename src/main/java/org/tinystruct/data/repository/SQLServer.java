/*******************************************************************************
 * Copyright  (c) 2023 James Mover Zhou
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *    http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 *******************************************************************************/
package org.tinystruct.data.repository;

import org.tinystruct.ApplicationException;
import org.tinystruct.data.DatabaseOperator;
import org.tinystruct.data.component.*;
import org.tinystruct.data.tools.SQLIdentifier;

import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.List;

public class SQLServer extends AbstractDataRepository {

    public SQLServer() {
    }

    /**
     * Append a record with a parameterized INSERT. Values are always bound, never embedded in
     * the SQL text.
     */
    @Override
    public boolean append(Field ready_fields, String table) throws ApplicationException {
        List<FieldInfo> columns = insertColumns(ready_fields);
        try (DatabaseOperator operator = new DatabaseOperator()) {
            PreparedStatement ps = operator.createPreparedStatement(insertSql(table, columns), false);
            bind(ps, columns);
            return operator.executeUpdate(ps) > 0;
        } catch (SQLException e) {
            throw new ApplicationException("Error appending record: " + e.getMessage(), e);
        }
    }

    /**
     * Append a new record to the database and return the generated ID.
     * <p>
     * If a field's "generate" property is set to true, its value will be used as
     * the returned ID. Otherwise the identity value is read from the driver's generated keys.
     * </p>
     *
     * @param ready_fields the fields ready for insertion.
     * @param table        the table to append the record to.
     * @return the generated ID if the operation is successful, null otherwise.
     * @throws ApplicationException if an application-specific error occurs.
     */
    @Override
    public Object appendAndGetId(Field ready_fields, String table) throws ApplicationException {
        List<FieldInfo> columns = insertColumns(ready_fields);
        Object id = null;
        for (FieldInfo field : columns) {
            if (field.isGenerate()) {
                id = field.value();
                break;
            }
        }

        try (DatabaseOperator operator = new DatabaseOperator()) {
            PreparedStatement ps = operator.createPreparedStatement(insertSql(table, columns), false, id == null);
            bind(ps, columns);
            if (id == null) {
                return operator.executeUpdateAndGetGeneratedId(ps);
            }
            operator.executeUpdate(ps);
            return id;
        } catch (SQLException e) {
            throw new ApplicationException("Error appending record and getting ID: " + e.getMessage(), e);
        }
    }

    /** Fields to insert, in order, skipping auto-increment columns. */
    static List<FieldInfo> insertColumns(Field ready_fields) {
        List<FieldInfo> columns = new ArrayList<>();
        for (Enumeration<String> keys = ready_fields.keys(); keys.hasMoreElements(); ) {
            FieldInfo field = ready_fields.get(keys.nextElement());
            if (!field.autoIncrement()) {
                columns.add(field);
            }
        }
        return columns;
    }

    /** Builds {@code INSERT INTO [table] ([a],[b]) VALUES(?,?)}. */
    static String insertSql(String table, List<FieldInfo> columns) {
        String cleanTable = stripBrackets(table);
        SQLIdentifier.requireTable(cleanTable);
        StringBuilder names = new StringBuilder();
        StringBuilder marks = new StringBuilder();
        for (FieldInfo field : columns) {
            if (names.length() > 0) {
                names.append(',');
                marks.append(',');
            }
            names.append(quoteColumn(field.getColumnName()));
            marks.append('?');
        }
        return "INSERT INTO " + quoteTable(cleanTable) + " (" + names + ") VALUES(" + marks + ")";
    }

    private static String stripBrackets(String identifier) {
        if (identifier == null) {
            throw new IllegalArgumentException("Invalid SQL identifier: null");
        }
        return identifier.replace("[", "").replace("]", "");
    }

    private static String quoteColumn(String column) {
        String clean = SQLIdentifier.requireName(stripBrackets(column));
        return "[" + clean + "]";
    }

    private static String quoteTable(String cleanTable) {
        String[] parts = cleanTable.split("\\.", -1);
        if (parts.length == 2) {
            return "[" + SQLIdentifier.requireName(parts[0]) + "].["
                    + SQLIdentifier.requireName(parts[1]) + "]";
        }
        return "[" + SQLIdentifier.requireName(cleanTable) + "]";
    }

    /**
     * Binds insert values by type. DATETIME is bound as a timestamp so the time part is kept,
     * which the old literal-based SQL also preserved.
     */
    private static void bind(PreparedStatement ps, List<FieldInfo> columns) throws SQLException {
        int i = 1;
        for (FieldInfo field : columns) {
            Object value = field.value();
            if (field.getType() == FieldType.BIT || field.getType() == FieldType.BOOLEAN) {
                ps.setBoolean(i++, field.booleanValue()); // null binds as false, as before
            } else if (value == null) {
                ps.setObject(i++, null);
            } else if (field.getType() == FieldType.DATETIME) {
                ps.setTimestamp(i++, new Timestamp(field.dateValue().getTime()));
            } else if (field.getType() == FieldType.DATE) {
                ps.setDate(i++, new java.sql.Date(field.dateValue().getTime()));
            } else if (field.getType() == FieldType.TEXT || field.getType() == FieldType.LONGTEXT) {
                ps.setString(i++, field.stringValue());
            } else {
                ps.setObject(i++, value);
            }
        }
    }
    @Override
    public boolean delete(Object Id, String table) throws ApplicationException {
        String cleanTable = stripBrackets(table);
        SQLIdentifier.requireTable(cleanTable);
        String SQL = "DELETE FROM " + quoteTable(cleanTable) + " WHERE id=?";

        try (DatabaseOperator operator = new DatabaseOperator()) {
            PreparedStatement ps = operator.preparedStatement(SQL, new Object[] {});
            ps.setObject(1, Id);
            return ps.executeUpdate() > 0;
        } catch (SQLException e) {
            throw new ApplicationException(e.getMessage(), e);
        }
    }

    @Override
    public boolean update(Field ready_fields, String table)
            throws ApplicationException {
        String cleanTable = stripBrackets(table);
        SQLIdentifier.requireTable(cleanTable);
        String dot = ",";
        StringBuilder expressions = new StringBuilder();
        FieldInfo currentField;

        Object Id = null;
        String idColumn = "id";
        List<String> fieldNames = new ArrayList<>();
        for (Enumeration<String> _field = ready_fields.keys(); _field.hasMoreElements();) {
            String currentProperty = _field.nextElement();
            currentField = ready_fields.get(currentProperty);

            if ("Id".equalsIgnoreCase(currentField.getName())) {
                Id = currentField.value();
                idColumn = SQLIdentifier.requireName(stripBrackets(currentField.getColumnName()));
                continue;
            }

            if (currentField.value() != null) {
                String colQuad = quoteColumn(currentField.getColumnName());
                fieldNames.add(currentProperty);
                if (expressions.length() == 0)
                    expressions.append(colQuad).append("=?");
                else
                    expressions.append(dot).append(colQuad).append("=?");
            }
        }

        String SQL = "UPDATE " + quoteTable(cleanTable) + " SET " + expressions + " WHERE [" + idColumn + "]=?";
        try (DatabaseOperator operator = new DatabaseOperator()) {
            PreparedStatement ps = operator.preparedStatement(SQL, new Object[] {});
            
            // Set parameters
            int i = 1;
            for (String fieldName : fieldNames) {
                currentField = ready_fields.get(fieldName);
                if ("int".equalsIgnoreCase(currentField.getType().getRealType())) {
                    ps.setInt(i++, currentField.intValue());
                } else if ("long".equalsIgnoreCase(currentField.getType().getRealType())) {
                    ps.setLong(i++, currentField.longValue());
                } else if (currentField.getType() == FieldType.TEXT || currentField.getType() == FieldType.LONGTEXT) {
                    ps.setString(i++, currentField.stringValue());
                } else if (currentField.getType() == FieldType.DATE || currentField.getType() == FieldType.DATETIME) {
                    ps.setDate(i++, new java.sql.Date(currentField.dateValue().getTime()));
                } else if (currentField.getType() == FieldType.BIT || currentField.getType() == FieldType.BOOLEAN) {
                    ps.setBoolean(i++, currentField.booleanValue());
                } else {
                    ps.setObject(i++, currentField.value());
                }
            }
            
            ps.setObject(i, Id);

            return ps.executeUpdate() > 0;
        } catch (SQLException e) {
            throw new ApplicationException("Error updating record: " + e.getMessage(), e);
        }
    }

    @Override
    public Type getType() {
        return Type.SQLServer;
    }

    @Override
    public Table find(String SQL, Object[] parameters) throws ApplicationException {

        Table table = new Table();
        List<Row> rows = new ArrayList<>();
        Row row;
        FieldInfo field;
        Field fields;

        try (DatabaseOperator operator = new DatabaseOperator()) {
            PreparedStatement preparedStatement = operator.preparedStatement(SQL, parameters);
            ResultSet resultSet = operator.executeQuery(preparedStatement);
            int cols = resultSet.getMetaData().getColumnCount();
            String[] fieldName = new String[cols];
            String[] fieldType = new String[cols];
            Object[] fieldValue = new Object[cols];

            for (int i = 0; i < cols; i++) {
                fieldName[i] = resultSet.getMetaData().getColumnName(i + 1);
                fieldType[i] = resultSet.getMetaData().getColumnTypeName(i + 1);
            }

            Object v_field;
            while (resultSet.next()) {
                row = new Row();
                fields = new Field();
                for (int i = 0; i < fieldName.length; i++) {
                    // First check if the value is NULL
                    if (resultSet.getObject(i + 1) == null) {
                        v_field = null;
                    } else {
                        // Get the appropriate data type based on fieldType[i]
                        // SQL Server data types:
                        // https://docs.microsoft.com/en-us/sql/t-sql/data-types/data-types-transact-sql
                        String type = fieldType[i].toUpperCase();

                        try {
                            if (type.contains("INT") || type.equals("SMALLINT") || type.equals("TINYINT")) {
                                // Handle all integer types (INT, SMALLINT, TINYINT, BIGINT)
                                if (type.equals("BIGINT")) {
                                    v_field = resultSet.getLong(i + 1);
                                } else {
                                    v_field = resultSet.getInt(i + 1);
                                }
                            } else if (type.equals("DECIMAL") || type.equals("NUMERIC") ||
                                    type.equals("MONEY") || type.equals("SMALLMONEY")) {
                                // Handle decimal types
                                v_field = resultSet.getBigDecimal(i + 1);
                            } else if (type.equals("FLOAT") || type.equals("REAL")) {
                                // Handle floating-point types
                                if (type.equals("REAL")) {
                                    v_field = resultSet.getFloat(i + 1);
                                } else {
                                    v_field = resultSet.getDouble(i + 1);
                                }
                            } else if (type.equals("BIT")) {
                                // Handle boolean types
                                v_field = resultSet.getBoolean(i + 1);
                            } else if (type.equals("DATE") || type.equals("DATETIME") ||
                                    type.equals("DATETIME2") || type.equals("SMALLDATETIME") ||
                                    type.equals("DATETIMEOFFSET")) {
                                // Handle date/time types
                                v_field = resultSet.getTimestamp(i + 1);
                            } else if (type.equals("TIME")) {
                                // Handle time type
                                v_field = resultSet.getTime(i + 1);
                            } else if (type.equals("BINARY") || type.equals("VARBINARY") ||
                                    type.equals("IMAGE") || type.contains("BLOB")) {
                                // Handle binary data
                                v_field = resultSet.getBytes(i + 1);
                            } else if (type.equals("UNIQUEIDENTIFIER")) {
                                // Handle GUID/UUID
                                v_field = resultSet.getString(i + 1);
                            } else if (type.equals("XML")) {
                                // Handle XML data
                                v_field = resultSet.getString(i + 1);
                            } else {
                                // Default to getString for CHAR, VARCHAR, NCHAR, NVARCHAR, TEXT, NTEXT, etc.
                                v_field = resultSet.getString(i + 1);
                            }
                        } catch (SQLException e) {
                            // Fallback to getObject if specific getter fails
                            v_field = resultSet.getObject(i + 1);
                        }
                    }

                    // Keep null values as null instead of converting to empty string
                    fieldValue[i] = v_field;
                    field = new FieldInfo();
                    field.append("name", fieldName[i]);
                    field.append("value", fieldValue[i]);
                    field.append("type", fieldType[i]);

                    fields.append(field.getName(), field);
                }
                row.append(fields);
                rows.add(row);
            }
        } catch (Exception e) {
            throw new ApplicationException(e.getMessage(), e);
        }

        table.addAll(rows);
        return table;
    }

}
