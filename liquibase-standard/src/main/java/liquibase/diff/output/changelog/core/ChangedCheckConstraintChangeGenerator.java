package liquibase.diff.output.changelog.core;

import liquibase.change.Change;
import liquibase.database.Database;
import liquibase.database.core.MySQLDatabase;
import liquibase.diff.ObjectDifferences;
import liquibase.diff.output.DiffOutputControl;
import liquibase.diff.output.changelog.ChangeGeneratorChain;
import liquibase.diff.output.changelog.ChangedObjectChangeGenerator;
import liquibase.diff.output.changelog.portable.CatalogQueries;
import liquibase.diff.output.changelog.portable.ChangeTarget;
import liquibase.diff.output.changelog.portable.DefinitionQueries;
import liquibase.diff.output.changelog.portable.ObjectKind;
import liquibase.structure.DatabaseObject;
import liquibase.structure.core.CheckConstraint;
import liquibase.structure.core.Column;
import liquibase.structure.core.Table;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Replaces check constraints whose condition or state changed.
 */
public class ChangedCheckConstraintChangeGenerator extends AbstractSchemaLogicChangeGenerator implements ChangedObjectChangeGenerator {

    @Override
    public int getPriority(Class<? extends DatabaseObject> objectType, Database database) {
        return CheckConstraint.class.isAssignableFrom(objectType) && CatalogQueries.supports(database) ? PRIORITY_DEFAULT : PRIORITY_NONE;
    }

    @Override
    public Class<? extends DatabaseObject>[] runAfterTypes() {
        return new Class[]{Table.class, Column.class};
    }

    @Override
    public Class<? extends DatabaseObject>[] runBeforeTypes() {
        return null;
    }

    @Override
    public Change[] fixChanged(DatabaseObject changedObject, ObjectDifferences differences, DiffOutputControl control, Database referenceDatabase, Database comparisonDatabase, ChangeGeneratorChain chain) {
        CheckConstraint constraint = (CheckConstraint) changedObject;
        if (constraint.getBody() == null) {
            return new Change[0];
        }
        ChangeTarget target = in(new ChangeTarget(ChangeTarget.Action.REPLACE, ObjectKind.CHECK_CONSTRAINT)
                .on(constraint.getTableName()).named(constraint.getName()), constraint, control);
        target.upToDateWhen(DefinitionQueries.upToDate(constraint, target, referenceDatabase));

        String alterTable = "ALTER TABLE " + escape(constraint.getTableName(), Table.class, constraint, control, referenceDatabase);
        String name = referenceDatabase.escapeObjectName(constraint.getName(), CheckConstraint.class);
        if (referenceDatabase instanceof MySQLDatabase) {
            // one statement, because MySQL can't undo the first of two
            return new Change[]{sql(target, alterTable + dropCheck(referenceDatabase) + name + ", ADD CONSTRAINT " + name + " " + constraint.getBody())};
        }
        List<Change> changes = new ArrayList<>();
        changes.add(sql(target, alterTable + " DROP CONSTRAINT " + name));
        changes.addAll(Arrays.asList(MissingCheckConstraintChangeGenerator.addChanges(constraint, target, control, referenceDatabase)));
        return changes.toArray(new Change[0]);
    }
}
