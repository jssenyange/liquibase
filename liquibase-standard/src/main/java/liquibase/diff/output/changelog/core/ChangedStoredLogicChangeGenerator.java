package liquibase.diff.output.changelog.core;

import liquibase.change.Change;
import liquibase.change.core.RawSQLChange;
import liquibase.database.Database;
import liquibase.database.core.AbstractPostgresDatabase;
import liquibase.database.core.MSSQLDatabase;
import liquibase.diff.ObjectDifferences;
import liquibase.diff.output.DiffOutputControl;
import liquibase.diff.output.changelog.ChangeGeneratorChain;
import liquibase.diff.output.changelog.ChangedObjectChangeGenerator;
import liquibase.diff.output.changelog.portable.CatalogQueries;
import liquibase.diff.output.changelog.portable.ChangeTarget;
import liquibase.diff.output.changelog.portable.DefinitionQueries;
import liquibase.structure.DatabaseObject;
import liquibase.structure.core.*;
import liquibase.util.CreateStatement;
import liquibase.util.SqlTokens;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Replaces triggers, functions and procedures whose source or state changed.
 */
public class ChangedStoredLogicChangeGenerator extends AbstractSchemaLogicChangeGenerator implements ChangedObjectChangeGenerator {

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
    public Change[] fixChanged(DatabaseObject changedObject, ObjectDifferences differences, DiffOutputControl control, Database referenceDatabase, Database comparisonDatabase, ChangeGeneratorChain chain) {
        StoredDatabaseLogic<?> logic = (StoredDatabaseLogic<?>) changedObject;
        if (logic.getBody() == null) {
            return new Change[0];
        }
        ChangeTarget target = in(MissingStoredLogicChangeGenerator.target(logic, ChangeTarget.Action.REPLACE), logic, control);
        String statement = MissingStoredLogicChangeGenerator.createStatement(logic, target, control, referenceDatabase);
        target.upToDateWhen(DefinitionQueries.upToDate(logic, target, statement, referenceDatabase));

        List<Change> changes = new ArrayList<>();
        if (referenceDatabase instanceof MSSQLDatabase) {
            statement = CreateStatement.parse(statement, referenceDatabase).createOrAlter();
        } else if (!canReplace(logic, (StoredDatabaseLogic<?>) differences.getComparisonObject(), referenceDatabase)) {
            changes.add(dropIfExists(logic, target, control, referenceDatabase));
        }
        statement = MissingStoredLogicChangeGenerator.inFiringOrder(logic, statement, referenceDatabase, comparisonDatabase);
        changes.addAll(Arrays.asList(MissingStoredLogicChangeGenerator.createChanges(logic, target, statement, control, referenceDatabase)));
        return changes.toArray(new Change[0]);
    }

    private static RawSQLChange dropIfExists(StoredDatabaseLogic<?> logic, ChangeTarget target, DiffOutputControl control, Database database) {
        return sql(target, "DROP " + target.getKind().name() + " IF EXISTS " + nameToDrop(target, logic, control, database));
    }

    /**
     * PostgreSQL replaces a function only if its result and the names of its arguments stay the same. MySQL replaces
     * nothing, and in PostgreSQL triggers can only be replaced since version 14.
     */
    private static boolean canReplace(StoredDatabaseLogic<?> logic, StoredDatabaseLogic<?> old, Database database) {
        return database instanceof AbstractPostgresDatabase && !(logic instanceof Trigger) && old != null && old.getBody() != null
                && interfaceOf(logic, database).equals(interfaceOf(old, database));
    }

    private static String interfaceOf(StoredDatabaseLogic<?> logic, Database database) {
        String definition = CreateStatement.parse(logic.getBody(), database).afterName();
        if (definition == null) {
            return logic.getBody();
        }
        // pg_get_functiondef always writes the language right after the arguments and the result
        int language = definition.indexOf("\n LANGUAGE ");
        return SqlTokens.normalizeWhitespace(language < 0 ? definition : definition.substring(0, language), database);
    }
}
