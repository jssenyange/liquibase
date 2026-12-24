package liquibase.diff.output.changelog.core;

import liquibase.change.Change;
import liquibase.database.Database;
import liquibase.diff.output.DiffOutputControl;
import liquibase.diff.output.changelog.ChangeGeneratorChain;
import liquibase.diff.output.changelog.UnexpectedObjectChangeGenerator;
import liquibase.diff.output.changelog.portable.CatalogQueries;
import liquibase.diff.output.changelog.portable.ChangeTarget;
import liquibase.diff.output.changelog.portable.ObjectKind;
import liquibase.structure.DatabaseObject;
import liquibase.structure.core.*;

/**
 * Drops triggers, functions, procedures, custom types and check constraints that exist only in the compared database.
 */
public class UnexpectedSchemaLogicChangeGenerator extends AbstractSchemaLogicChangeGenerator implements UnexpectedObjectChangeGenerator {

    @Override
    public int getPriority(Class<? extends DatabaseObject> objectType, Database database) {
        boolean known = Trigger.class.isAssignableFrom(objectType) || Function.class.isAssignableFrom(objectType)
                || StoredProcedure.class.isAssignableFrom(objectType) || UserDefinedType.class.isAssignableFrom(objectType)
                || CheckConstraint.class.isAssignableFrom(objectType);
        return known && CatalogQueries.supports(database) ? PRIORITY_DEFAULT : PRIORITY_NONE;
    }

    @Override
    public Class<? extends DatabaseObject>[] runAfterTypes() {
        return null;
    }

    @Override
    public Class<? extends DatabaseObject>[] runBeforeTypes() {
        return new Class[]{Table.class};
    }

    @Override
    public Change[] fixUnexpected(DatabaseObject object, DiffOutputControl control, Database referenceDatabase, Database comparisonDatabase, ChangeGeneratorChain chain) {
        ChangeTarget target;
        String drop;
        if (object instanceof CheckConstraint constraint) {
            target = new ChangeTarget(ChangeTarget.Action.DROP, ObjectKind.CHECK_CONSTRAINT).on(constraint.getTableName()).named(constraint.getName());
            drop = "ALTER TABLE " + escape(constraint.getTableName(), Table.class, constraint, control, referenceDatabase)
                    + dropCheck(referenceDatabase)
                    + referenceDatabase.escapeObjectName(constraint.getName(), CheckConstraint.class);
        } else if (object instanceof UserDefinedType type) {
            target = new ChangeTarget(ChangeTarget.Action.DROP, ObjectKind.TYPE).named(type.getName());
            drop = (type.getKind() == UserDefinedType.Kind.DOMAIN ? "DROP DOMAIN " : "DROP TYPE ") + nameToDrop(target, type, control, referenceDatabase);
        } else {
            target = MissingStoredLogicChangeGenerator.target((StoredDatabaseLogic<?>) object, ChangeTarget.Action.DROP);
            drop = "DROP " + target.getKind().name() + " " + nameToDrop(target, object, control, referenceDatabase);
        }
        return new Change[]{sql(in(target, object, control), drop)};
    }
}
