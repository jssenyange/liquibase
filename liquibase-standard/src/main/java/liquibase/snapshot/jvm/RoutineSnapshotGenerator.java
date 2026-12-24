package liquibase.snapshot.jvm;

import liquibase.database.Database;
import liquibase.database.core.AbstractPostgresDatabase;
import liquibase.database.core.MSSQLDatabase;
import liquibase.exception.DatabaseException;
import liquibase.structure.core.Schema;
import liquibase.structure.core.StoredDatabaseLogic;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * What reading procedures and functions has in common.
 */
public abstract class RoutineSnapshotGenerator<T extends StoredDatabaseLogic<T>> extends SchemaLogicSnapshotGenerator<T> {

    /** Present on MySQL routines: a hash of the definition that a query can compute too. */
    public static final String FINGERPRINT = "fingerprint";
    /** For a query on information_schema.routines. */
    public static final String MYSQL_FINGERPRINT = "MD5(REPLACE(CONCAT_WS('|', routine_definition, dtd_identifier, is_deterministic, sql_data_access, "
            + "security_type, routine_comment, (SELECT SUM(CRC32(CONCAT_WS(' ', p.ordinal_position, p.parameter_mode, p.parameter_name, p.dtd_identifier))) "
            + "FROM information_schema.parameters p WHERE p.specific_schema = routine_schema AND p.specific_name = routine_name "
            + "AND p.routine_type = routines.routine_type)), CHAR(13), ''))";

    private final String kind;
    private final String mssqlTypes;
    private final String postgresKinds;

    protected RoutineSnapshotGenerator(Class<T> type, String kind, String mssqlTypes, String postgresKinds) {
        super(type);
        this.kind = kind;
        this.mssqlTypes = mssqlTypes;
        this.postgresKinds = postgresKinds;
    }

    @Override
    protected boolean supportsPostgres(AbstractPostgresDatabase database) {
        return database.supportsStoredLogicSnapshot();
    }

    protected abstract T create(String name);

    protected abstract void setArguments(T routine, String name, String arguments);

    @Override
    protected List<T> read(Schema schema, Database database) throws DatabaseException {
        String schemaName = schemaName(schema, database);
        List<T> routines;
        if (database instanceof MSSQLDatabase) {
            routines = readMssql(database, schemaName);
        } else if (database instanceof AbstractPostgresDatabase) {
            routines = readPostgres(database, schemaName);
        } else {
            routines = readMysql(database, schemaName);
        }
        routines.forEach(routine -> routine.setSchema(schema));
        return routines;
    }

    private List<T> readMssql(Database database, String schemaName) throws DatabaseException {
        List<T> routines = new ArrayList<>();
        for (Map<String, ?> row : MssqlModules.read(database, schemaName, mssqlTypes)) {
            String definition = MssqlModules.definition(row, kind, this);
            if (definition != null) {
                T routine = create(text(row, "NAME")).setBody(definition);
                MssqlModules.copySettings(row, routine);
                routines.add(routine);
            }
        }
        return routines;
    }

    private List<T> readPostgres(Database database, String schemaName) throws DatabaseException {
        if (database.getDatabaseMajorVersion() < 11) {
            warn("Not captured: " + kind + "s can only be read from PostgreSQL 11 and later");
            return new ArrayList<>();
        }
        List<T> routines = new ArrayList<>();
        for (Map<String, ?> row : query(database, "SELECT p.proname AS name, oidvectortypes(p.proargtypes) AS arguments, pg_get_functiondef(p.oid) AS definition "
                + "FROM pg_proc p JOIN pg_namespace n ON n.oid = p.pronamespace WHERE n.nspname = ? AND p.prokind IN (" + postgresKinds + ") "
                + notInternal("pg_proc", "p.oid") + " ORDER BY 1, 2", schemaName)) {
            String name = text(row, "NAME");
            String arguments = text(row, "ARGUMENTS");
            T routine = create(name + "(" + arguments + ")").setBody(normalizeLineEndings(text(row, "DEFINITION")));
            setArguments(routine, name, arguments);
            routines.add(routine);
        }
        return routines;
    }

    /**
     * @return a condition that leaves out objects that belong to an extension or were created for another object
     */
    static String notInternal(String catalog, String oid) {
        return "AND NOT EXISTS (SELECT 1 FROM pg_depend d WHERE d.classid = '" + catalog + "'::regclass AND d.objid = " + oid + " AND d.deptype IN ('e', 'i'))";
    }

    /**
     * @return a condition that leaves out tables and composite types that belong to an extension
     */
    static String notFromExtension(String oid) {
        return "AND NOT EXISTS (SELECT 1 FROM pg_depend d WHERE d.classid = 'pg_class'::regclass AND d.objid = " + oid + " AND d.deptype = 'e')";
    }

    private List<T> readMysql(Database database, String schemaName) throws DatabaseException {
        List<T> routines = new ArrayList<>();
        for (Map<String, ?> row : query(database, "SELECT routine_name AS NAME, " + MYSQL_FINGERPRINT + " AS FINGERPRINT FROM information_schema.routines WHERE routine_schema = ? AND routine_type = ? "
                + "ORDER BY routine_name", schemaName, kind.toUpperCase())) {
            String name = text(row, "NAME");
            List<Map<String, ?>> source = query(database, "SHOW CREATE " + kind.toUpperCase() + " " + mysqlName(schemaName) + "." + mysqlName(name));
            String definition = source.isEmpty() ? null : text(source.get(0), "CREATE " + kind.toUpperCase());
            if (definition == null) {
                warn("Not captured: you have no permission to read the source of " + kind + " " + name);
            } else {
                T routine = create(name).setBody(normalizeLineEndings(withoutDefiner(definition)));
                routine.setAttribute(FINGERPRINT, text(row, "FINGERPRINT"));
                routines.add(routine);
            }
        }
        return routines;
    }

    static String mysqlName(String name) {
        return "`" + name.replace("`", "``") + "`";
    }

    /**
     * The definer is an account, which another server may not have.
     */
    static String withoutDefiner(String definition) {
        return definition.replaceFirst("(?i)^(CREATE\\s+)DEFINER\\s*=\\s*(`(?:[^`]|``)*`|\\S+?)@(`(?:[^`]|``)*`|\\S+)\\s+", "$1");
    }
}
