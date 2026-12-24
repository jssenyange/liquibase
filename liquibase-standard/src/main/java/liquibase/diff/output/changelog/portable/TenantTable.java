package liquibase.diff.output.changelog.portable;

import liquibase.database.AbstractJdbcDatabase;
import liquibase.database.Database;
import liquibase.database.jvm.JdbcConnection;
import liquibase.exception.DatabaseException;
import liquibase.exception.UnexpectedLiquibaseException;
import liquibase.structure.core.Column;
import liquibase.structure.core.Table;

import java.math.BigDecimal;
import java.sql.DatabaseMetaData;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Pattern;

/**
 * How the rows of a table belong to a tenant: by a column of their own, or by what they refer to.
 */
public class TenantTable {

    private static final Set<Integer> NUMBERS = Set.of(Types.BIGINT, Types.INTEGER, Types.SMALLINT, Types.TINYINT, Types.NUMERIC, Types.DECIMAL);

    private static final Pattern NEW_UUID = Pattern.compile("(?i)\\b(?:newid|newsequentialid|gen_random_uuid|uuid_generate_v\\w+|uuidv[47]|uuid)\\s*\\(");

    /**
     * A foreign key.
     */
    record Reference(String table, List<String> columns, List<String> referencedColumns) {
    }

    private final Table table;
    /** Null when it has none. */
    private String tenantColumn;
    private boolean numericTenant;
    private String identityColumn;
    /** Types by column name in lower case. */
    private final Map<String, String> types = new HashMap<>();
    private List<String> primaryKey = List.of();
    /** Every set of columns that identifies a row, the primary key first. Not the ones that only do so for some rows. */
    private final List<List<String>> keys = new ArrayList<>();
    private final List<Reference> references = new ArrayList<>();
    /** Columns that get a new UUID by default. */
    private final List<String> generatedUuids = new ArrayList<>();

    private TenantTable(Table table) {
        this.table = table;
    }

    public static TenantTable read(Table table, Database database, String tenantColumn) {
        TenantTable result = new TenantTable(table);
        if (!(database.getConnection() instanceof JdbcConnection connection) || !(database instanceof AbstractJdbcDatabase jdbcDatabase)) {
            return result;
        }
        String catalog = jdbcDatabase.getJdbcCatalogName(table.getSchema());
        String schema = jdbcDatabase.getJdbcSchemaName(table.getSchema());
        try {
            DatabaseMetaData metaData = connection.getMetaData();
            result.readColumns(metaData, catalog, schema, tenantColumn);
            result.readKeys(metaData, catalog, schema, TableMetadata.partialIndexes(connection, schema, table.getName(), database));
            result.readReferences(metaData, catalog, schema);
            // some tables have an id that they don't declare as a key
            result.generatedUuids.forEach(result::addKey);
            return result;
        } catch (SQLException | DatabaseException e) {
            throw new UnexpectedLiquibaseException("Cannot read the keys of table " + table.getName(), e);
        }
    }

    private void readColumns(DatabaseMetaData metaData, String catalog, String schema, String wanted) throws SQLException {
        String escape = metaData.getSearchStringEscape();
        try (ResultSet rs = metaData.getColumns(catalog, TableMetadata.escapePattern(schema, escape), TableMetadata.escapePattern(table.getName(), escape), "%")) {
            while (rs.next()) {
                String column = rs.getString("COLUMN_NAME");
                String defaultValue = rs.getString("COLUMN_DEF");
                if (defaultValue != null && NEW_UUID.matcher(defaultValue).find()) {
                    generatedUuids.add(column);
                }
                types.put(lower(column), lower(String.valueOf(rs.getString("TYPE_NAME"))));
                int type = rs.getInt("DATA_TYPE");
                if (column.equalsIgnoreCase(wanted)) {
                    tenantColumn = column;
                    numericTenant = NUMBERS.contains(type);
                }
                if ("YES".equalsIgnoreCase(rs.getString("IS_AUTOINCREMENT"))) {
                    identityColumn = column;
                }
            }
        }
    }

    private void readKeys(DatabaseMetaData metaData, String catalog, String schema, Set<String> partial) throws SQLException {
        TreeMap<Short, String> primary = new TreeMap<>();
        try (ResultSet rs = metaData.getPrimaryKeys(catalog, schema, table.getName())) {
            while (rs.next()) {
                primary.put(rs.getShort("KEY_SEQ"), rs.getString("COLUMN_NAME"));
            }
        }
        primaryKey = List.copyOf(primary.values());
        if (!primary.isEmpty()) {
            keys.add(primaryKey);
        }
        TreeMap<String, TreeMap<Short, String>> indexes = new TreeMap<>();
        try (ResultSet rs = metaData.getIndexInfo(catalog, schema, table.getName(), true, true)) {
            while (rs.next()) {
                String index = rs.getString("INDEX_NAME");
                if (index == null || rs.getShort("TYPE") == DatabaseMetaData.tableIndexStatistic) {
                    continue;
                }
                String column = rs.getString("COLUMN_NAME");
                if (rs.getString("FILTER_CONDITION") != null || column == null) {
                    partial.add(index);
                } else {
                    // PostgreSQL's driver quotes some names here
                    indexes.computeIfAbsent(index, name -> new TreeMap<>()).put(rs.getShort("ORDINAL_POSITION"), column.replaceAll("^\"|\"$", ""));
                }
            }
        }
        partial.forEach(indexes::remove);
        indexes.values().forEach(columns -> {
            // PostgreSQL's driver also reports the columns that an index only includes, which nothing tells apart
            List<String> key = List.copyOf(columns.values());
            if (!keys.contains(key) && columns.values().stream().allMatch(this::hasColumn)) {
                keys.add(key);
            }
        });
    }

    private void readReferences(DatabaseMetaData metaData, String catalog, String schema) throws SQLException {
        Map<String, Reference> found = new LinkedHashMap<>();
        try (ResultSet rs = metaData.getImportedKeys(catalog, schema, table.getName())) {
            while (rs.next()) {
                String referenced = lower(rs.getString("PKTABLE_NAME"));
                Reference reference = found.computeIfAbsent(rs.getString("FK_NAME") + " " + referenced, name -> new Reference(referenced, new ArrayList<>(), new ArrayList<>()));
                reference.columns().add(rs.getString("FKCOLUMN_NAME"));
                reference.referencedColumns().add(rs.getString("PKCOLUMN_NAME"));
            }
        }
        references.addAll(found.values());
    }

    /**
     * @return the condition for the rows that can belong to the tenant, or null if none can
     */
    public String rowsOf(String tenant, Database database) {
        if (tenantColumn != null) {
            return " WHERE " + database.escapeObjectName(tenantColumn, Column.class) + " = " + literal(tenant);
        }
        return references.isEmpty() ? null : "";
    }

    /**
     * @return the tenant as a value for the tenant column
     */
    private String literal(String tenant) {
        if (!numericTenant) {
            return "'" + tenant + "'";
        }
        try {
            return new BigDecimal(tenant).toPlainString();
        } catch (NumberFormatException e) {
            throw new UnexpectedLiquibaseException("Tenant " + tenant + " can't exist, because " + table.getName() + "." + tenantColumn + " is a number");
        }
    }

    /**
     * Makes a column count as a key, unless it refers to something else.
     */
    void addKey(String column) {
        if (!hasKey(column) && references.stream().noneMatch(reference -> RowGuard.containsIgnoreCase(reference.columns(), column))) {
            keys.add(List.of(column));
        }
    }

    boolean hasKey(String column) {
        return keys.stream().anyMatch(key -> key.size() == 1 && key.get(0).equalsIgnoreCase(column));
    }

    /**
     * @return the names of all columns, in lower case
     */
    Set<String> getColumns() {
        return types.keySet();
    }

    boolean isJson(String column) {
        return String.valueOf(types.get(lower(column))).startsWith("json");
    }

    Table getTable() {
        return table;
    }

    String getName() {
        return table.getName();
    }

    String getTenantColumn() {
        return tenantColumn;
    }

    boolean isNumericTenant() {
        return numericTenant;
    }

    String getIdentityColumn() {
        return identityColumn;
    }

    List<String> getPrimaryKey() {
        return primaryKey;
    }

    List<List<String>> getKeys() {
        return keys;
    }

    List<Reference> getReferences() {
        return references;
    }

    boolean hasColumn(String name) {
        return types.containsKey(lower(name));
    }

    /**
     * @return whether the column has a type for UUIDs, instead of having them as text
     */
    boolean isUuid(String column) {
        String type = types.get(lower(column));
        return "uuid".equals(type) || "uniqueidentifier".equals(type);
    }

    static String lower(String name) {
        return name.toLowerCase(Locale.ROOT);
    }
}
