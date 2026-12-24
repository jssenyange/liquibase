package liquibase.diff.compare.core;

import liquibase.database.Database;
import liquibase.database.core.MSSQLDatabase;
import liquibase.diff.ObjectDifferences;
import liquibase.diff.compare.CompareControl;
import liquibase.diff.compare.DatabaseObjectComparator;
import liquibase.diff.compare.DatabaseObjectComparatorChain;
import liquibase.diff.output.changelog.portable.CatalogQueries;
import liquibase.snapshot.jvm.RoutineSnapshotGenerator;
import liquibase.snapshot.jvm.TriggerSnapshotGenerator;
import liquibase.structure.DatabaseObject;
import liquibase.structure.core.CheckConstraint;
import liquibase.structure.core.Function;
import liquibase.structure.core.StoredProcedure;
import liquibase.structure.core.Trigger;
import liquibase.structure.core.UserDefinedType;
import liquibase.util.CreateStatement;
import liquibase.util.SqlTokens;
import liquibase.util.StringUtil;

import java.util.Locale;
import java.util.Set;

/**
 * Compares triggers, routines, custom types and check constraints. Triggers and check constraints also need to be on the
 * same table, because some databases allow the same name on several, and white space in definitions doesn't matter.
 */
public class SchemaLogicComparator implements DatabaseObjectComparator {

    private static final String BODY = "body";
    private static final String ARGUMENTS = "arg";

    @Override
    public int getPriority(Class<? extends DatabaseObject> objectType, Database database) {
        boolean known = Trigger.class.isAssignableFrom(objectType) || CheckConstraint.class.isAssignableFrom(objectType)
                || Function.class.isAssignableFrom(objectType) || StoredProcedure.class.isAssignableFrom(objectType)
                || UserDefinedType.class.isAssignableFrom(objectType);
        return known && CatalogQueries.supports(database) ? PRIORITY_TYPE : PRIORITY_NONE;
    }

    @Override
    public String[] hash(DatabaseObject databaseObject, Database accordingTo, DatabaseObjectComparatorChain chain) {
        String routine = routineName(databaseObject);
        // so that it is found by both names, see isSameObject
        return routine == null ? chain.hash(databaseObject, accordingTo)
                : new String[]{databaseObject.getName().toLowerCase(Locale.ROOT), routine.toLowerCase(Locale.ROOT)};
    }

    @Override
    public boolean isSameObject(DatabaseObject databaseObject1, DatabaseObject databaseObject2, Database accordingTo, DatabaseObjectComparatorChain chain) {
        if (routineName(databaseObject1) != null && routineName(databaseObject2) != null
                && (databaseObject1.getAttribute(ARGUMENTS, String.class) == null) != (databaseObject2.getAttribute(ARGUMENTS, String.class) == null)) {
            // only PostgreSQL has the arguments in the name, so between it and another database only the rest can be compared
            return routineName(databaseObject1).equalsIgnoreCase(routineName(databaseObject2));
        }
        return chain.isSameObject(databaseObject1, databaseObject2, accordingTo)
                && StringUtil.trimToEmpty(tableName(databaseObject1)).equalsIgnoreCase(StringUtil.trimToEmpty(tableName(databaseObject2)));
    }

    @Override
    public ObjectDifferences findDifferences(DatabaseObject databaseObject1, DatabaseObject databaseObject2, Database accordingTo,
                                             CompareControl compareControl, DatabaseObjectComparatorChain chain, Set<String> exclude) {
        // the rest either identifies the object or is part of its definition
        exclude.addAll(Set.of(BODY, ARGUMENTS, "name", "tableName", "functionName", "procedureName", "kind", "baseType", "values",
                RoutineSnapshotGenerator.FINGERPRINT, TriggerSnapshotGenerator.FIRES_ON, TriggerSnapshotGenerator.FIRING_ORDER));
        ObjectDifferences differences = chain.findDifferences(databaseObject1, databaseObject2, accordingTo, compareControl, exclude);
        String body1 = databaseObject1.getAttribute(BODY, String.class);
        String body2 = databaseObject2.getAttribute(BODY, String.class);
        if (body1 != null && body2 != null && !normalize(databaseObject1, body1, accordingTo).equals(normalize(databaseObject2, body2, accordingTo))) {
            differences.addDifference(BODY, body1, body2);
        }
        return differences;
    }

    private static String normalize(DatabaseObject object, String body, Database database) {
        String definition = body;
        if (!(object instanceof CheckConstraint || object instanceof UserDefinedType)) {
            // the name can be written with or without a schema and quotes, and what is before it doesn't change the object
            String rest = CreateStatement.parse(CreateStatement.parse(body, database).withNames("n", "t"), database).afterName();
            definition = rest == null ? body : rest;
        }
        String normalized = SqlTokens.normalizeWhitespace(definition, database);
        // Liquibase adds one when it creates the object
        return database instanceof MSSQLDatabase ? SqlTokens.withoutFinalSemicolon(normalized) : normalized;
    }

    private static String routineName(DatabaseObject object) {
        if (object instanceof Function function) {
            return function.getFunctionName();
        }
        return object instanceof StoredProcedure ? StoredProcedure.getProcedureName(object) : null;
    }

    private static String tableName(DatabaseObject object) {
        return object.getAttribute("tableName", String.class);
    }
}
