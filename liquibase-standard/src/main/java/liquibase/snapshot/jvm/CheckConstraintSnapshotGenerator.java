package liquibase.snapshot.jvm;

import liquibase.database.Database;
import liquibase.database.core.AbstractPostgresDatabase;
import liquibase.database.core.MSSQLDatabase;
import liquibase.database.core.MariaDBDatabase;
import liquibase.exception.DatabaseException;
import liquibase.structure.core.CheckConstraint;
import liquibase.structure.core.Schema;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Reads check constraints.
 */
public class CheckConstraintSnapshotGenerator extends SchemaLogicSnapshotGenerator<CheckConstraint> {

    /** A hash of the condition, for a query on information_schema.table_constraints. */
    public static final String MYSQL_FINGERPRINT = "MD5(CONCAT(enforced, (SELECT c.check_clause FROM information_schema.check_constraints c "
            + "WHERE c.constraint_schema = table_constraints.constraint_schema AND c.constraint_name = table_constraints.constraint_name)))";

    private static final Pattern MYSQL_CHECK = Pattern.compile("^\\s*CONSTRAINT `((?:[^`]|``)+)` (CHECK \\(.*\\))( /\\*!80016 NOT ENFORCED \\*/)?,?$");

    public CheckConstraintSnapshotGenerator() {
        super(CheckConstraint.class);
    }

    @Override
    protected boolean supportsPostgres(AbstractPostgresDatabase database) {
        return database.supportsCheckConstraintSnapshot();
    }

    @Override
    protected List<CheckConstraint> read(Schema schema, Database database) throws DatabaseException {
        String schemaName = schemaName(schema, database);
        List<CheckConstraint> constraints;
        if (database instanceof MSSQLDatabase) {
            constraints = readMssql(database, schemaName);
        } else if (database instanceof AbstractPostgresDatabase) {
            constraints = readPostgres(database, schemaName);
        } else {
            constraints = readMysql(database, schemaName);
        }
        constraints.forEach(constraint -> constraint.setSchema(schema));
        return constraints;
    }

    private List<CheckConstraint> readMssql(Database database, String schemaName) throws DatabaseException {
        List<CheckConstraint> constraints = new ArrayList<>();
        for (Map<String, ?> row : query(database, "SELECT c.name AS NAME, o.name AS TABLE_NAME, c.definition AS DEFINITION, c.is_disabled AS IS_DISABLED, "
                + "c.is_not_trusted AS NOT_TRUSTED, c.is_not_for_replication AS NOT_FOR_REPLICATION FROM sys.check_constraints c "
                + "JOIN sys.tables o ON o.object_id = c.parent_object_id WHERE SCHEMA_NAME(o.schema_id) = ? AND c.is_ms_shipped = 0 ORDER BY o.name, c.name", schemaName)) {
            constraints.add(new CheckConstraint().setName(text(row, "NAME")).setTableName(text(row, "TABLE_NAME"))
                    .setBody("CHECK " + (flag(row, "NOT_FOR_REPLICATION") ? "NOT FOR REPLICATION " : "") + normalizeLineEndings(text(row, "DEFINITION")))
                    .setDisabled(flag(row, "IS_DISABLED")).setTrusted(!flag(row, "NOT_TRUSTED")));
        }
        return constraints;
    }

    private List<CheckConstraint> readPostgres(Database database, String schemaName) throws DatabaseException {
        List<CheckConstraint> constraints = new ArrayList<>();
        for (Map<String, ?> row : query(database, "SELECT c.conname AS name, t.relname AS table_name, pg_get_constraintdef(c.oid, true) AS definition "
                + "FROM pg_constraint c JOIN pg_class t ON t.oid = c.conrelid JOIN pg_namespace n ON n.oid = t.relnamespace "
                + "WHERE n.nspname = ? AND c.contype = 'c' AND c.conislocal " + RoutineSnapshotGenerator.notFromExtension("t.oid") + " ORDER BY 2, 1", schemaName)) {
            constraints.add(new CheckConstraint().setName(text(row, "NAME")).setTableName(text(row, "TABLE_NAME"))
                    .setBody(normalizeLineEndings(text(row, "DEFINITION"))));
        }
        return constraints;
    }

    /**
     * The definition in information_schema has its quotes escaped, so it is taken from the CREATE TABLE statement.
     */
    private List<CheckConstraint> readMysql(Database database, String schemaName) throws DatabaseException {
        List<CheckConstraint> constraints = new ArrayList<>();
        for (Map<String, ?> table : query(database, "SELECT DISTINCT table_name AS TABLE_NAME FROM information_schema.table_constraints "
                + "WHERE table_schema = ? AND constraint_type = 'CHECK' ORDER BY table_name", schemaName)) {
            String tableName = text(table, "TABLE_NAME");
            Map<String, String> fingerprints = new HashMap<>();
            if (!(database instanceof MariaDBDatabase)) {
                query(database, "SELECT constraint_name AS NAME, " + MYSQL_FINGERPRINT + " AS FINGERPRINT FROM information_schema.table_constraints "
                        + "WHERE table_schema = ? AND table_name = ? AND constraint_type = 'CHECK'", schemaName, tableName)
                        .forEach(row -> fingerprints.put(text(row, "NAME"), text(row, "FINGERPRINT")));
            }
            String source = text(query(database, "SHOW CREATE TABLE " + RoutineSnapshotGenerator.mysqlName(schemaName) + "."
                    + RoutineSnapshotGenerator.mysqlName(tableName)).get(0), "CREATE TABLE");
            for (String line : source.split("\n")) {
                Matcher check = MYSQL_CHECK.matcher(line);
                if (check.matches()) {
                    String name = check.group(1).replace("``", "`");
                    CheckConstraint constraint = new CheckConstraint().setName(name).setTableName(tableName)
                            .setBody(check.group(2) + (check.group(3) == null ? "" : " NOT ENFORCED"));
                    constraint.setAttribute(RoutineSnapshotGenerator.FINGERPRINT, fingerprints.get(name));
                    constraints.add(constraint);
                }
            }
        }
        return constraints;
    }
}
