package liquibase.diff.output.changelog.portable;

import liquibase.database.AbstractJdbcDatabase;
import liquibase.database.Database;
import liquibase.database.core.MSSQLDatabase;
import liquibase.database.core.MySQLDatabase;
import liquibase.database.jvm.JdbcConnection;
import liquibase.exception.DatabaseException;
import liquibase.exception.UnexpectedLiquibaseException;
import liquibase.structure.core.Table;
import lombok.Getter;

import java.sql.DatabaseMetaData;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.util.*;

/**
 * What needs to be known about a table to export its rows: which columns identify a row, and which can't be inserted.
 */
@Getter
public class TableMetadata {

    private static final Set<String> INCOMPARABLE_TYPES = Set.of("xml", "json", "jsonb", "geometry", "geography", "hierarchyid",
            "sql_variant", "point", "line", "lseg", "box", "path", "polygon", "circle");
    /** The legacy large types, which other databases have too but can compare. */
    private static final Set<String> INCOMPARABLE_MSSQL_TYPES = Set.of("text", "ntext", "image");

    /** Columns that identify a row. Empty when the table has neither a primary key nor a usable unique index. */
    private final List<String> keyColumns = new ArrayList<>();
    /** The column whose values the database assigns, or null. */
    private String identityColumn;
    /** Columns whose value the database always works out itself, so inserting one fails. */
    private final Set<String> generatedColumns = new HashSet<>();
    /** Columns that can't be used in an equals comparison, or not reliably. */
    private final Set<String> incomparableColumns = new HashSet<>();

    public static TableMetadata read(Table table, Database database) {
        if (!(database.getConnection() instanceof JdbcConnection connection) || !(database instanceof AbstractJdbcDatabase jdbcDatabase)) {
            return new TableMetadata();
        }
        String catalog = jdbcDatabase.getJdbcCatalogName(table.getSchema());
        String schema = jdbcDatabase.getJdbcSchemaName(table.getSchema());
        TableMetadata result = new TableMetadata();
        try {
            DatabaseMetaData metaData = connection.getMetaData();
            Set<String> nullable = result.readColumns(metaData, catalog, schema, table.getName(), database);
            if (database instanceof MySQLDatabase) {
                result.readMysqlGeneratedColumns(connection, catalog, table.getName());
            }
            result.readPrimaryKey(metaData, catalog, schema, table.getName());
            if (result.keyColumns.isEmpty()) {
                result.readUniqueIndex(metaData, catalog, schema, table.getName(), nullable, partialIndexes(connection, schema, table.getName(), database));
            }
            return result;
        } catch (SQLException | DatabaseException e) {
            throw new UnexpectedLiquibaseException("Cannot read the key of table " + table.getName(), e);
        }
    }

    private Set<String> readColumns(DatabaseMetaData metaData, String catalog, String schema, String table, Database database) throws SQLException {
        Set<String> nullable = new HashSet<>();
        String escape = metaData.getSearchStringEscape();
        try (ResultSet rs = metaData.getColumns(catalog, escapePattern(schema, escape), escapePattern(table, escape), "%")) {
            while (rs.next()) {
                String column = rs.getString("COLUMN_NAME");
                String typeName = String.valueOf(rs.getString("TYPE_NAME")).toLowerCase(Locale.ROOT);
                int type = rs.getInt("DATA_TYPE");
                if (rs.getInt("NULLABLE") != DatabaseMetaData.columnNoNulls) {
                    nullable.add(column);
                }
                if ("YES".equalsIgnoreCase(readOptional(rs, "IS_AUTOINCREMENT"))) {
                    identityColumn = column;
                }
                boolean rowVersion = database instanceof MSSQLDatabase && (typeName.equals("timestamp") || typeName.equals("rowversion"));
                boolean reliable = !(database instanceof MySQLDatabase);
                if (rowVersion || (reliable && "YES".equalsIgnoreCase(readOptional(rs, "IS_GENERATEDCOLUMN")) && !column.equals(identityColumn))) {
                    generatedColumns.add(column);
                }
                boolean incomparable = INCOMPARABLE_TYPES.contains(typeName)
                        || (database instanceof MSSQLDatabase && INCOMPARABLE_MSSQL_TYPES.contains(typeName));
                if (incomparable || isInexact(type) || isLargeObject(type)) {
                    incomparableColumns.add(column);
                }
            }
        }
        return nullable;
    }

    /**
     * The driver also reports columns that merely have a function as their default value, so this asks the database.
     */
    private void readMysqlGeneratedColumns(JdbcConnection connection, String catalog, String table) throws SQLException, DatabaseException {
        String sql = "SELECT column_name FROM information_schema.columns WHERE table_schema = ? AND table_name = ? "
                + "AND (extra LIKE '%VIRTUAL%' OR extra LIKE '%STORED%' OR extra LIKE '%PERSISTENT%')";
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, catalog);
            statement.setString(2, table);
            try (ResultSet rs = statement.executeQuery()) {
                while (rs.next()) {
                    generatedColumns.add(rs.getString(1));
                }
            }
        }
    }

    private static boolean isInexact(int type) {
        return type == Types.FLOAT || type == Types.REAL || type == Types.DOUBLE;
    }

    private static boolean isLargeObject(int type) {
        return type == Types.BLOB || type == Types.CLOB || type == Types.NCLOB || type == Types.BINARY || type == Types.VARBINARY
                || type == Types.LONGVARBINARY;
    }

    private void readPrimaryKey(DatabaseMetaData metaData, String catalog, String schema, String table) throws SQLException {
        SortedMap<Short, String> columns = new TreeMap<>();
        try (ResultSet rs = metaData.getPrimaryKeys(catalog, schema, table)) {
            while (rs.next()) {
                columns.put(rs.getShort("KEY_SEQ"), rs.getString("COLUMN_NAME"));
            }
        }
        keyColumns.addAll(columns.values());
    }

    private void readUniqueIndex(DatabaseMetaData metaData, String catalog, String schema, String table, Set<String> nullable, Set<String> partial) throws SQLException {
        // sorted by name, so that the same index is picked every time
        SortedMap<String, SortedMap<Short, String>> indexes = new TreeMap<>();
        Set<String> unusable = new HashSet<>(partial);
        try (ResultSet rs = metaData.getIndexInfo(catalog, schema, table, true, true)) {
            while (rs.next()) {
                String index = rs.getString("INDEX_NAME");
                if (index == null || rs.getShort("TYPE") == DatabaseMetaData.tableIndexStatistic) {
                    continue;
                }
                String column = rs.getString("COLUMN_NAME");
                if (rs.getString("FILTER_CONDITION") != null || column == null || nullable.contains(column) || incomparableColumns.contains(column)) {
                    // a partial index, an expression, or a column that can be null doesn't identify every row
                    unusable.add(index);
                    continue;
                }
                indexes.computeIfAbsent(index, name -> new TreeMap<>()).put(rs.getShort("ORDINAL_POSITION"), column);
            }
        }
        indexes.keySet().removeAll(unusable);
        if (!indexes.isEmpty()) {
            keyColumns.addAll(indexes.get(indexes.firstKey()).values());
        }
    }

    /**
     * The driver of SQL Server doesn't say which indexes only have some of the rows, so this asks the database.
     *
     * @return their names, or nothing for databases whose driver does
     */
    static Set<String> partialIndexes(JdbcConnection connection, String schema, String table, Database database) throws SQLException, DatabaseException {
        Set<String> result = new HashSet<>();
        if (database instanceof MSSQLDatabase) {
            String sql = "SELECT i.name FROM sys.indexes i JOIN sys.objects o ON o.object_id = i.object_id WHERE i.has_filter = 1 AND o.name = ? AND SCHEMA_NAME(o.schema_id) = COALESCE(?, SCHEMA_NAME())";
            try (PreparedStatement statement = connection.prepareStatement(sql)) {
                statement.setString(1, table);
                statement.setString(2, schema);
                try (ResultSet rs = statement.executeQuery()) {
                    while (rs.next()) {
                        result.add(rs.getString(1));
                    }
                }
            }
        }
        return result;
    }

    private static String readOptional(ResultSet rs, String column) {
        try {
            return rs.getString(column);
        } catch (SQLException e) {
            // older drivers don't report it
            return null;
        }
    }

    static String escapePattern(String name, String escape) {
        if (name == null || escape == null || escape.isEmpty()) {
            return name;
        }
        return name.replace(escape, escape + escape).replace("_", escape + "_").replace("%", escape + "%");
    }
}
