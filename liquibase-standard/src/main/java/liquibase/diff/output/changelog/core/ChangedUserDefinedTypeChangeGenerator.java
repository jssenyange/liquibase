package liquibase.diff.output.changelog.core;

import liquibase.change.Change;
import liquibase.change.core.RawSQLChange;
import liquibase.change.core.StopChange;
import liquibase.database.Database;
import liquibase.diff.ObjectDifferences;
import liquibase.diff.output.DiffOutputControl;
import liquibase.diff.output.changelog.ChangeGeneratorChain;
import liquibase.diff.output.changelog.ChangedObjectChangeGenerator;
import liquibase.diff.output.changelog.portable.CatalogQueries;
import liquibase.diff.output.changelog.portable.ChangeSetPostProcessor;
import liquibase.diff.output.changelog.portable.ChangeTarget;
import liquibase.diff.output.changelog.portable.ObjectKind;
import liquibase.structure.DatabaseObject;
import liquibase.structure.core.Table;
import liquibase.structure.core.UserDefinedType;

import java.util.ArrayList;
import java.util.List;

/**
 * Adds values to PostgreSQL enums. Other changes to a type depend on where it is used, so they are left to a person.
 */
public class ChangedUserDefinedTypeChangeGenerator extends AbstractSchemaLogicChangeGenerator implements ChangedObjectChangeGenerator {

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
    public Change[] fixChanged(DatabaseObject changedObject, ObjectDifferences differences, DiffOutputControl control, Database referenceDatabase, Database comparisonDatabase, ChangeGeneratorChain chain) {
        UserDefinedType type = (UserDefinedType) changedObject;
        UserDefinedType old = (UserDefinedType) differences.getComparisonObject();
        if (old != null && type.getKind() == UserDefinedType.Kind.ENUM && old.getKind() == UserDefinedType.Kind.ENUM && onlyAdds(old.getValues(), type.getValues())) {
            return addValues(type, old.getValues(), control, referenceDatabase);
        }
        StopChange stop = new StopChange();
        stop.setMessage("The custom data type " + type.getName() + " changed in a way that can't be generated, because columns may be using it. "
                + "Replace this <stop> with the SQL that changes it from: " + (old == null ? "?" : old.getBody()) + " to: " + type.getBody());
        stop.set(ChangeTarget.ATTRIBUTE, in(new ChangeTarget(ChangeTarget.Action.REPLACE, ObjectKind.TYPE).named(type.getName()), type, control));
        return new Change[]{stop};
    }

    private static boolean onlyAdds(List<String> before, List<String> after) {
        int found = 0;
        for (String value : after) {
            if (found < before.size() && before.get(found).equals(value)) {
                found++;
            }
        }
        return found == before.size() && !before.isEmpty();
    }

    private static Change[] addValues(UserDefinedType type, List<String> before, DiffOutputControl control, Database database) {
        List<Change> changes = new ArrayList<>();
        String alterType = "ALTER TYPE " + escape(type.getName(), UserDefinedType.class, type, control, database) + " ADD VALUE ";
        List<String> values = type.getValues();
        for (int i = 0; i < values.size(); i++) {
            if (!before.contains(values.get(i))) {
                ChangeTarget target = in(new ChangeTarget(ChangeTarget.Action.CREATE, ObjectKind.TYPE_VALUE).on(type.getName()).named(values.get(i)), type, control);
                String position = i == 0 ? " BEFORE " + literal(before.get(0)) : " AFTER " + literal(values.get(i - 1));
                RawSQLChange change = sql(target, alterType + literal(values.get(i)) + position);
                // older versions of PostgreSQL refuse this in a transaction
                change.set(ChangeSetPostProcessor.NO_TRANSACTION_ATTRIBUTE, true);
                changes.add(change);
            }
        }
        return changes.toArray(new Change[0]);
    }

    private static String literal(String value) {
        return "'" + value.replace("'", "''") + "'";
    }
}
