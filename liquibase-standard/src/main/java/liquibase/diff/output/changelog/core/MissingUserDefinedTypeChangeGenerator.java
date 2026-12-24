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
import liquibase.structure.core.Table;
import liquibase.structure.core.UserDefinedType;

/**
 * Creates custom data types.
 */
public class MissingUserDefinedTypeChangeGenerator extends AbstractSchemaLogicChangeGenerator implements MissingObjectChangeGenerator {

    @Override
    public int getPriority(Class<? extends DatabaseObject> objectType, Database database) {
        return UserDefinedType.class.isAssignableFrom(objectType) && CatalogQueries.supports(database) ? PRIORITY_DEFAULT : PRIORITY_NONE;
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
    public Change[] fixMissing(DatabaseObject missingObject, DiffOutputControl control, Database referenceDatabase, Database comparisonDatabase, ChangeGeneratorChain chain) {
        UserDefinedType type = (UserDefinedType) missingObject;
        if (type.getBody() == null) {
            return new Change[0];
        }
        String create = type.getKind() == UserDefinedType.Kind.DOMAIN ? "CREATE DOMAIN " : "CREATE TYPE ";
        return new Change[]{sql(in(new ChangeTarget(ChangeTarget.Action.CREATE, ObjectKind.TYPE).named(type.getName()), type, control),
                create + escape(type.getName(), UserDefinedType.class, type, control, referenceDatabase) + " " + type.getBody())};
    }
}
