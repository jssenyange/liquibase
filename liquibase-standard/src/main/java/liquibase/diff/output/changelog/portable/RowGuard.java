package liquibase.diff.output.changelog.portable;

import liquibase.change.ColumnConfig;
import liquibase.change.core.InsertDataChange;
import liquibase.database.Database;
import liquibase.database.core.AbstractPostgresDatabase;
import liquibase.database.core.MSSQLDatabase;
import liquibase.database.core.MySQLDatabase;
import liquibase.sqlgenerator.core.InsertGenerator;
import liquibase.statement.DatabaseFunction;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;

/**
 * Finds the columns that identify an exported row and writes the query that counts the rows matching them.
 */
public class RowGuard {

    private final InsertDataChange row;
    private final List<ColumnConfig> identifyingColumns = new ArrayList<>();
    private final boolean hasKey;

    /** The keys that each identify the row by themselves, when it is of a tenant. */
    private List<List<ColumnConfig>> alternatives;
    private List<String> idValues;

    /**
     * @param planned the row as it was exported, which knows its keys if it is of a tenant
     */
    public RowGuard(InsertDataChange row, TableMetadata table, InsertDataChange planned) {
        this(row, table);
        TenantRows.Keys keys = planned.get(TenantRows.KEYS_ATTRIBUTE, TenantRows.Keys.class);
        if (keys != null) {
            alternatives = keys.columns().stream().map(key -> row.getColumns().stream().filter(column -> containsIgnoreCase(key, column.getName())).toList()).toList();
            idValues = keys.idValues();
        }
    }

    public RowGuard(InsertDataChange row, TableMetadata table) {
        this.row = row;
        for (String key : table.getKeyColumns()) {
            row.getColumns().stream().filter(column -> column.getName().equalsIgnoreCase(key) && (isComparable(column) || BinaryValue.isBinary(column.getValueObject())))
                    .forEach(identifyingColumns::add);
        }
        // part of the key may have been excluded from the export
        this.hasKey = !table.getKeyColumns().isEmpty() && identifyingColumns.size() == table.getKeyColumns().size();
        if (!hasKey) {
            identifyingColumns.clear();
            row.getColumns().stream()
                    .filter(column -> !containsIgnoreCase(table.getIncomparableColumns(), column.getName()) && isComparable(column))
                    .forEach(identifyingColumns::add);
        }
    }

    private static boolean isComparable(ColumnConfig column) {
        return !(column.getValueObject() instanceof DatabaseFunction);
    }

    static boolean containsIgnoreCase(Collection<String> names, String name) {
        return names.stream().anyMatch(name::equalsIgnoreCase);
    }

    /**
     * @return the values of the row's key, or null if it has none
     */
    public List<String> getKeyValues() {
        if (alternatives != null) {
            return idValues;
        }
        if (!hasKey) {
            return null;
        }
        List<String> values = new ArrayList<>();
        for (ColumnConfig column : identifyingColumns) {
            Object value = column.getValueObject();
            if (BinaryValue.isBinary(value)) {
                values.add("0x" + BinaryValue.hex((DatabaseFunction) value)); // the same whatever the database
                continue;
            }
            values.add(value instanceof BigDecimal number ? number.toPlainString() : String.valueOf(value));
        }
        return values;
    }

    /**
     * Writes a query that returns 0 when the row still has to be inserted.
     *
     * @param occurrence 1 for the first row with these values, 2 for the second and so on. Only rows without a key can
     *                   have the same values more than once.
     */
    public String missingQuery(Database database, int occurrence, boolean singleLine) {
        StringBuilder sql = new StringBuilder("SELECT ")
                .append(occurrence == 1 ? "COUNT(*)" : "CASE WHEN COUNT(*) < " + occurrence + " THEN 0 ELSE 1 END")
                .append(" FROM ")
                .append(database.escapeTableName(row.getCatalogName(), row.getSchemaName(), row.getTableName()));
        if (alternatives == null) {
            return sql.append(identifyingColumns.isEmpty() ? "" : " WHERE ").append(condition(identifyingColumns, database, singleLine)).toString();
        }
        List<String> conditions = alternatives.stream().map(key -> condition(key, database, singleLine)).toList();
        return sql.append(" WHERE ").append(conditions.size() == 1 ? conditions.get(0) : "(" + String.join(") OR (", conditions) + ")").toString();
    }

    private String condition(List<ColumnConfig> columns, Database database, boolean singleLine) {
        StringBuilder sql = new StringBuilder();
        for (int i = 0; i < columns.size(); i++) {
            ColumnConfig column = columns.get(i);
            sql.append(i == 0 ? "" : " AND ")
                    .append(database.escapeColumnName(row.getCatalogName(), row.getSchemaName(), row.getTableName(), column.getName()));
            String value = literal(column.getValueObject(), database);
            sql.append("NULL".equals(value) ? " IS NULL" : " = " + (singleLine ? onOneLine(value, database) : value));
        }
        return sql.toString();
    }

    /**
     * @return text that is the same for rows that {@link #missingQuery} can't tell apart
     */
    public String getIdentity() {
        StringBuilder identity = new StringBuilder();
        List<ColumnConfig> columns = alternatives == null ? identifyingColumns : alternatives.stream().flatMap(List::stream).toList();
        for (ColumnConfig column : columns) {
            identity.append(column.getName()).append('=').append(column.getValueObject()).append('\u0000');
        }
        return identity.toString();
    }

    static String literal(Object value, Database database) {
        StringBuilder sql = new StringBuilder();
        // the same code that writes the value in the insert, so both always agree
        new InsertGenerator().appendValue(sql, database, value);
        return sql.toString();
    }

    /**
     * Liquibase sends SQL files to SQL Server with Windows line breaks, which would also change the ones inside values.
     * This writes those as character codes instead.
     */
    static void protectLineBreaks(InsertDataChange row, Database database) {
        for (ColumnConfig column : row.getColumns()) {
            String value = column.getValue();
            if (value != null && (value.indexOf('\n') >= 0 || value.indexOf('\r') >= 0)) {
                column.setValue(null);
                column.setValueComputed(new DatabaseFunction(onOneLine(literal(value, database), database)));
            }
        }
    }

    private static String onOneLine(String literal, Database database) {
        if (literal.indexOf('\n') < 0 && literal.indexOf('\r') < 0) {
            return literal;
        }
        if (database instanceof MySQLDatabase) {
            return literal.replace("\r", "\\r").replace("\n", "\\n");
        }
        String function = database instanceof AbstractPostgresDatabase ? "chr" : "char";
        String operator = database instanceof MSSQLDatabase ? " + " : " || ";
        String prefix = literal.startsWith("N'") ? "N'" : "'";
        return "(" + literal.replace("\r", "'" + operator + function + "(13)" + operator + prefix)
                .replace("\n", "'" + operator + function + "(10)" + operator + prefix) + ")";
    }
}
