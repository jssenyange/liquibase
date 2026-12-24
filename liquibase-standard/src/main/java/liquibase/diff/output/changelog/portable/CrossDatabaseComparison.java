package liquibase.diff.output.changelog.portable;

import liquibase.database.Database;
import liquibase.database.core.MySQLDatabase;
import liquibase.diff.Difference;
import liquibase.diff.ObjectDifferences;
import liquibase.exception.DatabaseException;
import liquibase.exception.UnexpectedLiquibaseException;
import liquibase.snapshot.DatabaseSnapshot;
import liquibase.snapshot.jvm.ComputedColumns;
import liquibase.structure.DatabaseObject;
import liquibase.structure.core.*;
import liquibase.util.SqlTokens;

import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Leaves out the differences between two types of database that are only two ways to say the same. Without it, everything
 * that a changelog has converted would be found again by the next comparison.
 */
public class CrossDatabaseComparison {

    private static final Map<Class<? extends DatabaseObject>, Set<String>> COMPARED = Map.of(
            PrimaryKey.class, Set.of("columns"),
            UniqueConstraint.class, Set.of("columns"),
            Index.class, Set.of("columns", "unique"),
            Sequence.class, Set.of("startValue", "incrementBy", "willCycle"),
            ForeignKey.class, Set.of("foreignKeyColumns", "primaryKeyColumns", "primaryKeyTable", "updateRule", "deleteRule"));

    private final DatabaseSnapshot reference;
    private final DatabaseSnapshot comparison;
    private final TargetDatabasePlanner planner;
    private final Map<DatabaseSnapshot, Map<String, Relation>> relations = new IdentityHashMap<>();
    private final Map<Relation, Set<String>> computedColumns = new IdentityHashMap<>();
    private final Set<String> foreignKeys = new HashSet<>();
    private final Set<String> uniqueIndexes = new HashSet<>();
    private List<Set<String>> namesInViews;

    /**
     * @param reference  describes what is wanted
     * @param comparison describes the database that the changelog is for
     */
    public CrossDatabaseComparison(DatabaseSnapshot reference, DatabaseSnapshot comparison) {
        this.reference = reference;
        this.comparison = comparison;
        this.planner = new TargetDatabasePlanner(reference, reference.getDatabase(), List.of(comparison.getDatabase()), new ChangelogProperties());
        for (DatabaseSnapshot snapshot : List.of(reference, comparison)) {
            Map<String, Relation> byName = new HashMap<>();
            snapshot.get(Table.class).forEach(table -> byName.put(key(table.getName()), table));
            snapshot.get(View.class).forEach(view -> byName.put(key(view.getName()), view));
            relations.put(snapshot, byName);
        }
        comparison.get(ForeignKey.class).stream().filter(fk -> fk.getForeignKeyTable() != null)
                .forEach(fk -> foreignKeys.add(key(fk.getForeignKeyTable().getName()) + "." + key(fk.getName())));
        reference.get(Index.class).stream().filter(index -> Boolean.TRUE.equals(index.isUnique()) && index.getRelation() != null)
                .forEach(index -> uniqueIndexes.add(key(index.getRelation().getName()) + "." + key(TargetDatabasePlanner.shorten(index.getName()))));
    }

    private static String key(String name) {
        return String.valueOf(name).toLowerCase(Locale.ROOT);
    }

    /**
     * Removes the differences that converting the object can't avoid.
     *
     * @return whether any are left
     */
    public boolean isDifferent(DatabaseObject object, ObjectDifferences differences) {
        if (object instanceof Column column) {
            Column actual = findColumn(comparison, column);
            if (actual != null && actual.getType() != null && column.getType() != null) {
                compareColumn(column, actual, differences);
            }
        }
        if (ConstraintOptions.filterOf(object) != null && comparison.getDatabase() instanceof MySQLDatabase) {
            differences.removeDifference("columns"); // the filter is a part of them there
        }
        Set<String> compared = COMPARED.get(object.getClass());
        if (compared != null) {
            for (Difference difference : List.copyOf(differences.getDifferences())) {
                if (!compared.contains(difference.getField()) || (isAllowed(difference.getReferenceValue()) && isAllowed(difference.getComparedValue()))) {
                    differences.removeDifference(difference.getField());
                }
            }
        }
        return differences.hasDifferences();
    }

    /** Not every database has both of these, and they only differ within a transaction. */
    private static boolean isAllowed(Object rule) {
        return rule == ForeignKeyConstraintType.importedKeyNoAction || rule == ForeignKeyConstraintType.importedKeyRestrict;
    }

    private void compareColumn(Column column, Column actual, ObjectDifferences differences) {
        if (isComputed(reference, column) && isComputed(comparison, actual)) {
            // the expressions can't be compared
            List.copyOf(differences.getDifferences()).stream().filter(difference -> !difference.getField().equals("remarks"))
                    .forEach(difference -> differences.removeDifference(difference.getField()));
            return;
        }
        if (differences.isDifferent("type") && planner.hasConvertedType(column, actual)) {
            differences.removeDifference("type");
        }
        if (differences.isDifferent("defaultValue") && planner.hasConvertedDefault(column, actual)) {
            differences.removeDifference("defaultValue");
        }
        if (planner.isRowVersion(column)) {
            differences.removeDifference("nullable");
        }
        // where a not null constraint can't have a name, a different one means nothing
        differences.removeDifference("notNullConstraintName");
    }

    /**
     * @param missing whether the comparison found the object only in the reference, and not only in the compared database
     * @return whether the other database has it all the same
     */
    public boolean isInBoth(DatabaseObject object, boolean missing) {
        if (object instanceof Column column) {
            return findColumn(missing ? comparison : reference, column) != null;
        } else if (object instanceof UniqueConstraint unique) {
            // MySQL reports every unique index as a constraint too
            return !missing && unique.getRelation() != null && uniqueIndexes.contains(key(unique.getRelation().getName()) + "." + key(TargetDatabasePlanner.shorten(unique.getName())));
        } else if (object instanceof Index index) {
            // MySQL makes one for each foreign key, and needs it
            return !missing && comparison.getDatabase() instanceof MySQLDatabase && index.getRelation() != null
                    && foreignKeys.contains(key(index.getRelation().getName()) + "." + key(index.getName()));
        }
        return false;
    }

    /**
     * @param object something that is only in the compared database
     * @return whether a view, which this comparison leaves as it is, reads it, or the table that only exists there with it
     */
    public boolean isUsedByView(DatabaseObject object) {
        Relation table = object instanceof Table self ? self
                : object instanceof Column column ? column.getRelation()
                : object instanceof Index index ? index.getRelation()
                : object instanceof PrimaryKey pk ? pk.getTable()
                : object instanceof UniqueConstraint unique ? unique.getRelation()
                : object instanceof ForeignKey fk ? fk.getForeignKeyTable() : null;
        if (table == null || !isNamedInView(table.getName(), null)) {
            return false;
        }
        boolean onlyThere = !relations.get(reference).containsKey(key(table.getName()));
        return onlyThere || (object instanceof Column && isNamedInView(table.getName(), object.getName()));
    }

    /**
     * @return whether this is a column of a table that both databases have
     */
    public boolean isOnSharedTable(DatabaseObject object) {
        return object instanceof Column column && column.getRelation() != null && relations.get(reference).containsKey(key(column.getRelation().getName()));
    }

    private boolean isNamedInView(String table, String column) {
        return namesInViews().stream().anyMatch(names -> names.contains(key(table)) && (column == null || names.contains(key(column)) || names.contains("*")));
    }

    private List<Set<String>> namesInViews() {
        if (namesInViews == null) {
            namesInViews = comparison.get(View.class).stream()
                    .filter(view -> view.getDefinition() != null && !comparison.getDatabase().isSystemObject(view))
                    .map(view -> SqlTokens.of(view.getDefinition(), comparison.getDatabase()).stream()
                            .filter(token -> token.isName() || token.isSymbol('*')).map(token -> key(token.text())).collect(Collectors.toSet()))
                    .toList();
        }
        return namesInViews;
    }

    private Column findColumn(DatabaseSnapshot snapshot, Column column) {
        Relation relation = column.getRelation() == null ? null : relations.get(snapshot).get(key(column.getRelation().getName()));
        return relation == null ? null : relation.getColumns().stream().filter(other -> key(other.getName()).equals(key(column.getName()))).findFirst().orElse(null);
    }

    private boolean isComputed(DatabaseSnapshot snapshot, Column column) {
        if (!(relations.get(snapshot).get(key(column.getRelation().getName())) instanceof Table table)) {
            return false;
        }
        Set<String> computed = computedColumns.get(table);
        if (computed == null) {
            computed = new HashSet<>();
            try {
                for (String name : ComputedColumns.read(table, snapshot.getDatabase()).keySet()) {
                    computed.add(key(name));
                }
            } catch (DatabaseException e) {
                throw new UnexpectedLiquibaseException("Cannot read the computed columns of table " + table.getName(), e);
            }
            computedColumns.put(table, computed);
        }
        return computed.contains(key(column.getName()));
    }

    /**
     * @return whether both databases are of a type that can be compared in this way
     */
    public static boolean supports(Database reference, Database comparison) {
        return TargetDatabases.supports(reference) && TargetDatabases.supports(comparison) && !reference.getShortName().equals(comparison.getShortName());
    }
}
