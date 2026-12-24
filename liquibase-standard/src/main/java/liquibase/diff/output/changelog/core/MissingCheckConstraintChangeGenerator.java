package liquibase.diff.output.changelog.core;

import liquibase.change.Change;
import liquibase.database.Database;
import liquibase.diff.output.DiffOutputControl;
import liquibase.diff.output.changelog.ChangeGeneratorChain;
import liquibase.diff.output.changelog.MissingObjectChangeGenerator;
import liquibase.diff.output.changelog.portable.CatalogQueries;
import liquibase.diff.output.changelog.portable.ChangeTarget;
import liquibase.diff.output.changelog.portable.ObjectKind;
import liquibase.structure.DatabaseObject;
import liquibase.structure.core.CheckConstraint;
import liquibase.structure.core.Column;
import liquibase.structure.core.Table;

import java.util.ArrayList;
import java.util.List;

/**
 * Adds check constraints.
 */
public class MissingCheckConstraintChangeGenerator extends AbstractSchemaLogicChangeGenerator implements MissingObjectChangeGenerator {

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
    public Change[] fixMissing(DatabaseObject missingObject, DiffOutputControl control, Database referenceDatabase, Database comparisonDatabase, ChangeGeneratorChain chain) {
        CheckConstraint constraint = (CheckConstraint) missingObject;
        if (constraint.getBody() == null) {
            return new Change[0];
        }
        ChangeTarget target = in(new ChangeTarget(ChangeTarget.Action.CREATE, ObjectKind.CHECK_CONSTRAINT)
                .on(constraint.getTableName()).named(constraint.getName()), constraint, control);
        return addChanges(constraint, target, control, referenceDatabase);
    }

    static Change[] addChanges(CheckConstraint constraint, ChangeTarget target, DiffOutputControl control, Database database) {
        String alterTable = "ALTER TABLE " + escape(constraint.getTableName(), Table.class, constraint, control, database);
        String name = database.escapeObjectName(constraint.getName(), CheckConstraint.class);
        List<Change> changes = new ArrayList<>();
        changes.add(sql(target, alterTable + (constraint.isTrusted() ? "" : " WITH NOCHECK") + " ADD CONSTRAINT " + name + " " + constraint.getBody()));
        if (constraint.isDisabled()) {
            changes.add(sql(target, alterTable + " NOCHECK CONSTRAINT " + name));
        }
        return changes.toArray(new Change[0]);
    }
}
