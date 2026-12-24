package liquibase.diff.output.changelog.core;

import liquibase.change.Change;
import liquibase.change.core.RawSQLChange;
import liquibase.database.Database;
import liquibase.database.AbstractJdbcDatabase;
import liquibase.database.core.AbstractPostgresDatabase;
import liquibase.database.core.MSSQLDatabase;
import liquibase.database.core.MySQLDatabase;
import liquibase.diff.DiffResult;
import liquibase.diff.output.DiffOutputControl;
import liquibase.diff.output.changelog.ChangeGeneratorChain;
import liquibase.diff.output.changelog.MissingObjectChangeGenerator;
import liquibase.diff.output.changelog.portable.CatalogQueries;
import liquibase.diff.output.changelog.portable.ChangeTarget;
import liquibase.diff.output.changelog.portable.ObjectKind;
import liquibase.snapshot.jvm.TriggerSnapshotGenerator;
import liquibase.structure.DatabaseObject;
import liquibase.structure.core.*;
import liquibase.util.CreateStatement;
import liquibase.util.SqlTokens;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * Creates triggers, functions and procedures from their source.
 */
public class MissingStoredLogicChangeGenerator extends AbstractSchemaLogicChangeGenerator implements MissingObjectChangeGenerator {

    @Override
    public int getPriority(Class<? extends DatabaseObject> objectType, Database database) {
        boolean known = Trigger.class.isAssignableFrom(objectType) || Function.class.isAssignableFrom(objectType)
                || StoredProcedure.class.isAssignableFrom(objectType);
        return known && CatalogQueries.supports(database) ? PRIORITY_DEFAULT : PRIORITY_NONE;
    }

    @Override
    public Class<? extends DatabaseObject>[] runAfterTypes() {
        return new Class[]{Table.class, Column.class, View.class};
    }

    @Override
    public Class<? extends DatabaseObject>[] runBeforeTypes() {
        return null;
    }

    @Override
    public Change[] fixMissing(DatabaseObject missingObject, DiffOutputControl control, Database referenceDatabase, Database comparisonDatabase, ChangeGeneratorChain chain) {
        StoredDatabaseLogic<?> logic = (StoredDatabaseLogic<?>) missingObject;
        if (logic.getBody() == null) {
            return new Change[0];
        }
        ChangeTarget target = in(target(logic, ChangeTarget.Action.CREATE), logic, control);
        String statement = inFiringOrder(logic, createStatement(logic, target, control, referenceDatabase), referenceDatabase, comparisonDatabase);
        return createChanges(logic, target, statement, control, referenceDatabase);
    }

    static ChangeTarget target(StoredDatabaseLogic<?> logic, ChangeTarget.Action action) {
        if (logic instanceof Trigger trigger) {
            return new ChangeTarget(action, ObjectKind.TRIGGER).on(trigger.getTableName()).named(trigger.getName());
        } else if (logic instanceof Function function) {
            return new ChangeTarget(action, ObjectKind.FUNCTION).named(function.getFunctionName()).withSignature(function.getArguments());
        }
        StoredProcedure procedure = (StoredProcedure) logic;
        return new ChangeTarget(action, ObjectKind.PROCEDURE).named(StoredProcedure.getProcedureName(procedure)).withSignature(procedure.getArguments());
    }

    /**
     * MySQL fires a new trigger after the ones that are already there, so one that has to come earlier needs to say so.
     */
    static String inFiringOrder(StoredDatabaseLogic<?> logic, String statement, Database referenceDatabase, Database comparisonDatabase) {
        if (!(logic instanceof Trigger trigger) || !(referenceDatabase instanceof MySQLDatabase) || !(comparisonDatabase instanceof AbstractJdbcDatabase compared)
                || !(compared.get("diffResult") instanceof DiffResult diff) || diff.getReferenceSnapshot() == null || diff.getComparisonSnapshot() == null) {
            return statement;
        }
        Trigger next = null;
        for (Trigger other : diff.getReferenceSnapshot().get(Trigger.class)) {
            if (firesWith(other, trigger) && order(other) > order(trigger) && (next == null || order(other) < order(next))
                    && diff.getComparisonSnapshot().get(Trigger.class).stream().anyMatch(existing -> existing.getName().equalsIgnoreCase(other.getName()) && firesWith(existing, trigger))) {
                next = other;
            }
        }
        List<SqlTokens.Token> tokens = SqlTokens.of(statement, referenceDatabase);
        for (int i = 0; next != null && i + 2 < tokens.size(); i++) {
            if (tokens.get(i).isWord("FOR") && tokens.get(i + 1).isWord("EACH") && tokens.get(i + 2).isWord("ROW")) {
                int end = tokens.get(i + 2).end();
                return statement.substring(0, end) + " PRECEDES " + referenceDatabase.escapeObjectName(next.getName(), Trigger.class) + statement.substring(end);
            }
        }
        return statement;
    }

    private static boolean firesWith(Trigger one, Trigger other) {
        return Objects.equals(one.getTableName(), other.getTableName())
                && Objects.equals(one.getAttribute(TriggerSnapshotGenerator.FIRES_ON, String.class), other.getAttribute(TriggerSnapshotGenerator.FIRES_ON, String.class));
    }

    private static int order(Trigger trigger) {
        return trigger.getAttribute(TriggerSnapshotGenerator.FIRING_ORDER, 0);
    }

    /**
     * @return the CREATE statement, with the settings it depends on and the state it leaves the object in
     */
    static Change[] createChanges(StoredDatabaseLogic<?> logic, ChangeTarget target, String statement, DiffOutputControl control, Database database) {
        List<RawSQLChange> before = new ArrayList<>();
        List<RawSQLChange> after = new ArrayList<>();
        for (String[] setting : new String[][]{{"quotedIdentifier", "QUOTED_IDENTIFIER"}, {"ansiNulls", "ANSI_NULLS"}}) {
            if (Boolean.FALSE.equals(logic.getAttribute(setting[0], Boolean.class))) {
                // SQL Server remembers these with the object
                before.add(sql(target, "SET " + setting[1] + " OFF"));
                after.add(sql(target, "SET " + setting[1] + " ON"));
            }
        }

        List<RawSQLChange> changes = new ArrayList<>(before);
        changes.add(sql(target, statement));
        changes.addAll(after);
        if (logic instanceof Trigger trigger) {
            String state = stateStatement(trigger, target.getAction() == ChangeTarget.Action.REPLACE, control, database);
            if (state != null) {
                changes.add(sql(target, state));
            }
        }
        return changes.toArray(new Change[0]);
    }

    static String createStatement(StoredDatabaseLogic<?> logic, ChangeTarget target, DiffOutputControl control, Database database) {
        String table = target.getTableName() == null ? null : escape(target.getTableName(), Table.class, logic, control, database);
        String name = database instanceof AbstractPostgresDatabase && logic instanceof Trigger
                ? database.escapeObjectName(target.getName(), Trigger.class) // belongs to its table, so has no schema of its own
                : escape(target.getName(), logic.getClass(), logic, control, database);
        return CreateStatement.parse(logic.getBody(), database).withNames(name, table);
    }

    private static String stateStatement(Trigger trigger, boolean replaced, DiffOutputControl control, Database database) {
        String table = escape(trigger.getTableName(), Table.class, trigger, control, database);
        if (database instanceof MSSQLDatabase) {
            String name = escape(trigger.getName(), Trigger.class, trigger, control, database);
            if (trigger.isDisabled()) {
                return "DISABLE TRIGGER " + name + " ON " + table;
            }
            return replaced ? "ENABLE TRIGGER " + name + " ON " + table : null;
        } else if (database instanceof AbstractPostgresDatabase) {
            String enabledFor = trigger.getAttribute(TriggerSnapshotGenerator.ENABLED_FOR, String.class);
            String action = trigger.isDisabled() ? "DISABLE" : enabledFor == null ? null : "ENABLE " + enabledFor;
            return action == null ? null : "ALTER TABLE " + table + " " + action + " TRIGGER " + database.escapeObjectName(trigger.getName(), Trigger.class);
        }
        return null;
    }
}
