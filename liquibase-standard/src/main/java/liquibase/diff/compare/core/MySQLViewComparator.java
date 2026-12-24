package liquibase.diff.compare.core;

import liquibase.database.Database;
import liquibase.database.core.MySQLDatabase;
import liquibase.diff.ObjectDifferences;
import liquibase.diff.compare.CompareControl;
import liquibase.diff.compare.DatabaseObjectComparator;
import liquibase.diff.compare.DatabaseObjectComparatorChain;
import liquibase.diff.output.changelog.portable.MysqlViews;
import liquibase.structure.DatabaseObject;
import liquibase.structure.core.View;

import java.util.Objects;
import java.util.Set;

/**
 * Compares views without the name of the database they are in, which MySQL makes part of their source.
 */
public class MySQLViewComparator implements DatabaseObjectComparator {

    @Override
    public int getPriority(Class<? extends DatabaseObject> objectType, Database database) {
        return View.class.isAssignableFrom(objectType) && database instanceof MySQLDatabase ? PRIORITY_DATABASE : PRIORITY_NONE;
    }

    @Override
    public String[] hash(DatabaseObject databaseObject, Database accordingTo, DatabaseObjectComparatorChain chain) {
        return chain.hash(databaseObject, accordingTo);
    }

    @Override
    public boolean isSameObject(DatabaseObject databaseObject1, DatabaseObject databaseObject2, Database accordingTo, DatabaseObjectComparatorChain chain) {
        return chain.isSameObject(databaseObject1, databaseObject2, accordingTo);
    }

    @Override
    public ObjectDifferences findDifferences(DatabaseObject databaseObject1, DatabaseObject databaseObject2, Database accordingTo,
                                             CompareControl compareControl, DatabaseObjectComparatorChain chain, Set<String> exclude) {
        exclude.add("definition");
        ObjectDifferences differences = chain.findDifferences(databaseObject1, databaseObject2, accordingTo, compareControl, exclude);
        View view1 = (View) databaseObject1;
        View view2 = (View) databaseObject2;
        if (!Objects.equals(MysqlViews.definitionWithoutOwnCatalog(view1), MysqlViews.definitionWithoutOwnCatalog(view2))) {
            differences.addDifference("definition", view1.getDefinition(), view2.getDefinition());
        }
        return differences;
    }
}
