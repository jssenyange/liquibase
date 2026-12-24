package liquibase.snapshot.jvm;

import liquibase.Scope;
import liquibase.database.Database;
import liquibase.database.core.AbstractPostgresDatabase;
import liquibase.database.core.MSSQLDatabase;
import liquibase.database.core.MySQLDatabase;
import liquibase.diff.compare.DatabaseObjectComparatorFactory;
import liquibase.exception.DatabaseException;
import liquibase.executor.ExecutorService;
import liquibase.snapshot.DatabaseSnapshot;
import liquibase.statement.core.RawParameterizedSqlStatement;
import liquibase.structure.DatabaseObject;
import liquibase.structure.core.Schema;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * Base for generators that read all objects of one type in a schema, including their definition, from the database's
 * own catalog. They support SQL Server, PostgreSQL and MySQL.
 */
public abstract class SchemaLogicSnapshotGenerator<T extends DatabaseObject> extends JdbcSnapshotGenerator {

    /** Present once the definition has been read. */
    private static final String BODY = "body";

    @SuppressWarnings("unchecked")
    protected SchemaLogicSnapshotGenerator(Class<T> type) {
        super(type, new Class[]{Schema.class});
    }

    @Override
    public int getPriority(Class<? extends DatabaseObject> objectType, Database database) {
        return supports(database) ? super.getPriority(objectType, database) : PRIORITY_NONE;
    }

    protected boolean supports(Database database) {
        return database instanceof MSSQLDatabase || database instanceof MySQLDatabase
                || (database instanceof AbstractPostgresDatabase postgres && supportsPostgres(postgres));
    }

    /**
     * @return whether this member of the PostgreSQL family has the catalog tables this generator reads
     */
    protected abstract boolean supportsPostgres(AbstractPostgresDatabase database);

    protected abstract List<T> read(Schema schema, Database database) throws DatabaseException;

    @Override
    protected void addTo(DatabaseObject foundObject, DatabaseSnapshot snapshot) throws DatabaseException {
        if (foundObject instanceof Schema schema) {
            for (T object : read(schema, snapshot.getDatabase())) {
                schema.addDatabaseObject(object);
            }
        }
    }

    @Override
    protected DatabaseObject snapshotObject(DatabaseObject example, DatabaseSnapshot snapshot) throws DatabaseException {
        if (example.getAttribute(BODY, String.class) != null) {
            return example;
        }
        if (example.getSchema() == null) {
            return null;
        }
        for (T object : read(example.getSchema(), snapshot.getDatabase())) {
            if (DatabaseObjectComparatorFactory.getInstance().isSameObject(object, example, null, snapshot.getDatabase())) {
                return object;
            }
        }
        return null;
    }

    /**
     * @return rows whose columns can be read by name in any case, because the case they come in depends on the database
     */
    protected static List<Map<String, ?>> query(Database database, String sql, Object... parameters) throws DatabaseException {
        List<Map<String, ?>> rows = new ArrayList<>();
        for (Map<String, ?> row : Scope.getCurrentScope().getSingleton(ExecutorService.class).getExecutor("jdbc", database)
                .queryForList(new RawParameterizedSqlStatement(sql, parameters))) {
            Map<String, Object> byName = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
            byName.putAll(row);
            rows.add(byName);
        }
        return rows;
    }

    protected static String text(Map<String, ?> row, String column) {
        Object value = row.get(column);
        return value == null ? null : value.toString();
    }

    /**
     * Definitions keep the line endings they were typed with, which would make the same object look different.
     */
    protected static String normalizeLineEndings(String definition) {
        return definition.replace("\r\n", "\n").replace('\r', '\n').trim();
    }

    protected static int number(Map<String, ?> row, String column) {
        Object value = row.get(column);
        return value instanceof Number n ? n.intValue() : 0;
    }

    protected static boolean flag(Map<String, ?> row, String column) {
        Object value = row.get(column);
        return value instanceof Boolean b ? b : number(row, column) != 0;
    }

    /** MySQL has catalogs where the others have schemas. */
    protected static String schemaName(Schema schema, Database database) {
        String name = database instanceof MySQLDatabase ? schema.getCatalogName() : schema.getName();
        if (name == null) {
            name = database instanceof MySQLDatabase ? database.getDefaultCatalogName() : database.getDefaultSchemaName();
        }
        return name;
    }

    protected void warn(String message) {
        Scope.getCurrentScope().getLog(getClass()).warning(message);
        Scope.getCurrentScope().getUI().sendMessage("WARNING: " + message);
    }

    /**
     * Warns about objects that can't be captured, so that they aren't lost unnoticed.
     */
    protected void warnNotCaptured(String kind, List<Map<String, ?>> rows) {
        if (!rows.isEmpty()) {
            warn("Not captured, because " + kind + " aren't supported: "
                    + String.join(", ", rows.stream().map(row -> text(row, "NAME")).toList()));
        }
    }
}
