package liquibase.snapshot.jvm;

import liquibase.database.Database;
import liquibase.database.jvm.JdbcConnection;
import liquibase.database.core.MSSQLDatabase;
import liquibase.database.core.MySQLDatabase;
import liquibase.exception.DatabaseException;
import liquibase.structure.core.Column;
import liquibase.structure.core.Schema;
import liquibase.structure.core.Table;

import java.util.HashMap;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Finds the columns whose value the database works out from other columns.
 */
public final class ComputedColumns {

    private static final Pattern MYSQL_COLUMN = Pattern.compile("^\\s*`((?:[^`]|``)+)` .*? GENERATED ALWAYS AS \\((.*)\\) (VIRTUAL|STORED|PERSISTENT)\\b.*$");
    private static final Pattern POSTGRES_DEFAULT = Pattern.compile("(?is)^GENERATED ALWAYS AS \\((.*)\\) (?:STORED|VIRTUAL)$");

    /**
     * @param stored whether the value is saved with the row, and not worked out each time it is read
     */
    public record Computed(String expression, boolean stored) {
    }

    private ComputedColumns() {
    }

    /**
     * @return the computed columns of a table by name
     */
    public static Map<String, Computed> read(Table table, Database database) throws DatabaseException {
        Map<String, Computed> result = new HashMap<>();
        for (Column column : table.getColumns()) {
            // the snapshot has these as a default value
            Matcher matcher = column.getDefaultValue() == null ? null : POSTGRES_DEFAULT.matcher(column.getDefaultValue().toString());
            if (matcher != null && matcher.matches()) {
                result.put(column.getName(), new Computed(matcher.group(1), true));
            }
        }
        Schema schema = table.getSchema();
        if (!(database.getConnection() instanceof JdbcConnection) || schema == null) {
            return result;
        }
        String schemaName = SchemaLogicSnapshotGenerator.schemaName(schema, database);
        if (database instanceof MSSQLDatabase) {
            for (Map<String, ?> row : SchemaLogicSnapshotGenerator.query(database, "SELECT c.name AS NAME, c.definition AS DEFINITION, c.is_persisted AS IS_PERSISTED "
                    + "FROM sys.computed_columns c JOIN sys.tables o ON o.object_id = c.object_id WHERE SCHEMA_NAME(o.schema_id) = ? AND o.name = ?", schemaName, table.getName())) {
                result.put(SchemaLogicSnapshotGenerator.text(row, "NAME"),
                        new Computed(SchemaLogicSnapshotGenerator.text(row, "DEFINITION"), SchemaLogicSnapshotGenerator.flag(row, "IS_PERSISTED")));
            }
        } else if (database instanceof MySQLDatabase && !SchemaLogicSnapshotGenerator.query(database, "SELECT 1 FROM information_schema.columns WHERE table_schema = ? "
                + "AND table_name = ? AND (extra LIKE '%VIRTUAL%' OR extra LIKE '%STORED%' OR extra LIKE '%PERSISTENT%') LIMIT 1", schemaName, table.getName()).isEmpty()) {
            // information_schema has the expression with its quotes escaped
            String source = SchemaLogicSnapshotGenerator.text(SchemaLogicSnapshotGenerator.query(database, "SHOW CREATE TABLE "
                    + RoutineSnapshotGenerator.mysqlName(schemaName) + "." + RoutineSnapshotGenerator.mysqlName(table.getName())).get(0), "CREATE TABLE");
            for (String line : source.split("\n")) {
                Matcher matcher = MYSQL_COLUMN.matcher(line);
                if (matcher.matches()) {
                    result.put(matcher.group(1).replace("``", "`"), new Computed(matcher.group(2), !matcher.group(3).equals("VIRTUAL")));
                }
            }
        }
        return result;
    }
}
