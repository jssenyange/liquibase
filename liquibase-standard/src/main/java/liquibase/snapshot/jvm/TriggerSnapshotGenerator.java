package liquibase.snapshot.jvm;

import liquibase.database.Database;
import liquibase.database.core.AbstractPostgresDatabase;
import liquibase.database.core.MSSQLDatabase;
import liquibase.exception.DatabaseException;
import liquibase.structure.core.Schema;
import liquibase.structure.core.Trigger;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Reads triggers on tables and views.
 */
public class TriggerSnapshotGenerator extends SchemaLogicSnapshotGenerator<Trigger> {

    /** What a MySQL trigger fires on, for keeping the order of triggers that fire together. */
    public static final String FIRES_ON = "firesOn";
    public static final String FIRING_ORDER = "firingOrder";
    /** Present on PostgreSQL triggers that don't fire in the default way: REPLICA or ALWAYS. */
    public static final String ENABLED_FOR = "enabledFor";

    public TriggerSnapshotGenerator() {
        super(Trigger.class);
    }

    @Override
    protected boolean supportsPostgres(AbstractPostgresDatabase database) {
        return database.supportsStoredLogicSnapshot();
    }

    @Override
    protected List<Trigger> read(Schema schema, Database database) throws DatabaseException {
        String schemaName = schemaName(schema, database);
        List<Trigger> triggers;
        if (database instanceof MSSQLDatabase) {
            triggers = readMssql(database, schemaName);
        } else if (database instanceof AbstractPostgresDatabase) {
            triggers = readPostgres(database, schemaName);
        } else {
            triggers = readMysql(database, schemaName);
        }
        triggers.forEach(trigger -> trigger.setSchema(schema));
        return triggers;
    }

    private List<Trigger> readMssql(Database database, String schemaName) throws DatabaseException {
        List<Trigger> triggers = new ArrayList<>();
        for (Map<String, ?> row : MssqlModules.read(database, schemaName, "'TR', 'TA'")) {
            String definition = MssqlModules.definition(row, "trigger", this);
            if (definition != null) {
                Trigger trigger = new Trigger().setName(text(row, "NAME")).setBody(definition)
                        .setTableName(text(row, "TABLE_NAME")).setDisabled(flag(row, "IS_DISABLED"));
                MssqlModules.copySettings(row, trigger);
                triggers.add(trigger);
            }
        }
        warnNotCaptured("database triggers", query(database, "SELECT name AS NAME FROM sys.triggers WHERE parent_class = 0 AND is_ms_shipped = 0 ORDER BY name"));
        return triggers;
    }

    private List<Trigger> readPostgres(Database database, String schemaName) throws DatabaseException {
        List<Trigger> triggers = new ArrayList<>();
        // a trigger on a partitioned table is repeated on each partition, where it depends on the original
        for (Map<String, ?> row : query(database, "SELECT g.tgname AS name, t.relname AS table_name, pg_get_triggerdef(g.oid, true) AS definition, g.tgenabled::text AS enabled "
                + "FROM pg_trigger g JOIN pg_class t ON t.oid = g.tgrelid JOIN pg_namespace n ON n.oid = t.relnamespace WHERE n.nspname = ? AND NOT g.tgisinternal "
                + "AND NOT EXISTS (SELECT 1 FROM pg_depend d WHERE d.classid = 'pg_trigger'::regclass AND d.objid = g.oid AND d.deptype IN ('e', 'i', 'P', 'S')) "
                + "ORDER BY 2, 1", schemaName)) {
            String enabled = text(row, "ENABLED");
            Trigger trigger = new Trigger().setName(text(row, "NAME")).setTableName(text(row, "TABLE_NAME"))
                    .setBody(normalizeLineEndings(text(row, "DEFINITION"))).setDisabled("D".equals(enabled));
            if ("R".equals(enabled) || "A".equals(enabled)) {
                trigger.setAttribute(ENABLED_FOR, "R".equals(enabled) ? "REPLICA" : "ALWAYS");
            }
            triggers.add(trigger);
        }
        warnNotCaptured("event triggers", query(database, "SELECT e.evtname AS name FROM pg_event_trigger e WHERE true "
                + RoutineSnapshotGenerator.notInternal("pg_event_trigger", "e.oid") + " ORDER BY 1"));
        return triggers;
    }

    private List<Trigger> readMysql(Database database, String schemaName) throws DatabaseException {
        List<Trigger> triggers = new ArrayList<>();
        for (Map<String, ?> row : query(database, "SELECT trigger_name AS NAME, event_object_table AS TABLE_NAME, action_timing AS TIMING, event_manipulation AS EVENT, "
                + "action_order AS ACTION_ORDER, action_statement AS STATEMENT FROM information_schema.triggers WHERE trigger_schema = ? "
                + "ORDER BY event_object_table, action_timing, event_manipulation, action_order", schemaName)) {
            String name = text(row, "NAME");
            String table = text(row, "TABLE_NAME");
            String event = text(row, "TIMING") + " " + text(row, "EVENT");
            Trigger trigger = new Trigger().setName(name).setTableName(table).setBody(normalizeLineEndings("CREATE TRIGGER "
                    + RoutineSnapshotGenerator.mysqlName(name) + " " + event + " ON " + RoutineSnapshotGenerator.mysqlName(table)
                    + " FOR EACH ROW " + text(row, "STATEMENT")));
            trigger.setAttribute(FIRES_ON, event);
            trigger.setAttribute(FIRING_ORDER, number(row, "ACTION_ORDER"));
            triggers.add(trigger);
        }
        warnNotCaptured("events", query(database, "SELECT event_name AS NAME FROM information_schema.events WHERE event_schema = ? ORDER BY event_name", schemaName));
        return triggers;
    }
}
