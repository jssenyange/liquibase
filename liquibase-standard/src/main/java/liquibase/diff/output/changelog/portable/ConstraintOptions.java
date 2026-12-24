package liquibase.diff.output.changelog.portable;

import liquibase.change.AddColumnConfig;
import liquibase.change.Change;
import liquibase.change.core.AddForeignKeyConstraintChange;
import liquibase.change.core.CreateIndexChange;
import liquibase.change.core.RawSQLChange;
import liquibase.database.Database;
import liquibase.database.core.AbstractPostgresDatabase;
import liquibase.diff.output.DiffOutputControl;
import liquibase.structure.DatabaseObject;
import liquibase.structure.core.*;

import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.stream.Collectors;

/**
 * Writes indexes and foreign keys in SQL when they have options that the changes for them can't express. Without the
 * filter, for example, a unique index would refuse rows that the original accepts.
 */
public final class ConstraintOptions {

    /** The condition on the rows in an index. */
    public static final String FILTER = "filter";
    /** Set on a foreign key that isn't enforced. */
    public static final String DISABLED = "disabled";
    /** Set on a foreign key that rows from before it may violate. */
    public static final String NOT_TRUSTED = "notTrusted";

    /** On the SQL for a foreign key, the change that creates it without its options. */
    static final String STANDARD_CHANGE_ATTRIBUTE = "changelogStandardChange";

    private ConstraintOptions() {
    }

    public static String filterOf(DatabaseObject object) {
        return object instanceof Index ? object.getAttribute(FILTER, String.class) : null;
    }

    static boolean isDisabled(DatabaseObject object) {
        return object instanceof ForeignKey && object.getAttribute(DISABLED, false);
    }

    static boolean isNotTrusted(DatabaseObject object) {
        return object instanceof ForeignKey && object.getAttribute(NOT_TRUSTED, false);
    }

    /**
     * @param change creates the index without its filter
     * @return what creates it with the filter, if it has one
     */
    public static Change[] apply(CreateIndexChange change, Index index, DiffOutputControl control, Database reference, Database comparison) {
        String filter = filterOf(index);
        if (filter == null || !canUse(control, reference, comparison)) {
            return new Change[]{change};
        }
        String columns = change.getColumns().stream().filter(column -> !Boolean.TRUE.equals(column.getIncluded()))
                .map(column -> column(column, index, reference)).collect(Collectors.joining(", "));
        List<String> includedNames = index.getIncludedColumns();
        String included = includedNames == null || includedNames.isEmpty() ? ""
                : " INCLUDE (" + includedNames.stream().map(name -> reference.escapeObjectName(name, Column.class)).collect(Collectors.joining(", ")) + ")";
        String using = reference instanceof AbstractPostgresDatabase && change.getUsing() != null ? " USING " + change.getUsing() : "";
        ChangeTarget target = new ChangeTarget(ChangeTarget.Action.CREATE, ObjectKind.INDEX).in(change.getCatalogName(), change.getSchemaName()).on(change.getTableName())
                .named(change.getIndexName()).withColumns(change.getColumns().stream().map(AddColumnConfig::getName).toList()).of(index);
        return new Change[]{sql(target, "CREATE " + (Boolean.TRUE.equals(change.isUnique()) ? "UNIQUE " : "") + "INDEX " + reference.escapeObjectName(change.getIndexName(), Index.class)
                + " ON " + table(change.getSchemaName(), change.getTableName(), reference) + using + " (" + columns + ")" + included + " WHERE " + filter)};
    }

    private static String column(AddColumnConfig column, Index index, Database database) {
        boolean expression = Boolean.TRUE.equals(column.getComputed()) || isExpression(column.getName(), index.getRelation());
        return (expression ? "(" + column.getName() + ")" : database.escapeObjectName(column.getName(), Column.class))
                + (Boolean.TRUE.equals(column.getDescending()) ? " DESC" : "");
    }

    /**
     * @return whether an index is on something other than a column, for which PostgreSQL gives the source as the name
     */
    static boolean isExpression(String name, Relation table) {
        return table != null && !table.getColumns().isEmpty() && table.getColumns().stream().noneMatch(column -> name.equalsIgnoreCase(column.getName()));
    }

    /**
     * @param change creates the foreign key as one that is enforced for all rows
     * @return what creates it as it is
     */
    public static Change[] apply(AddForeignKeyConstraintChange change, ForeignKey key, DiffOutputControl control, Database reference, Database comparison) {
        if (!(isDisabled(key) || isNotTrusted(key)) || !canUse(control, reference, comparison)) {
            return new Change[]{change};
        }
        ChangeTarget target = ChangeTarget.of(change).of(key);
        String alter = "ALTER TABLE " + table(change.getBaseTableSchemaName(), change.getBaseTableName(), reference);
        String name = reference.escapeObjectName(change.getConstraintName(), ForeignKey.class);
        RawSQLChange add = sql(target, alter + " WITH NOCHECK ADD CONSTRAINT " + name + " FOREIGN KEY (" + columns(change.getBaseColumnNames(), reference) + ") REFERENCES "
                + table(change.getReferencedTableSchemaName(), change.getReferencedTableName(), reference) + " (" + columns(change.getReferencedColumnNames(), reference) + ")"
                + rule(" ON DELETE ", change.getOnDelete()) + rule(" ON UPDATE ", change.getOnUpdate()));
        add.set(STANDARD_CHANGE_ATTRIBUTE, change);
        return isDisabled(key) ? new Change[]{add, sql(target, alter + " NOCHECK CONSTRAINT " + name)} : new Change[]{add};
    }

    private static String rule(String clause, String action) {
        return action == null || action.equalsIgnoreCase("NO ACTION") ? "" : clause + action;
    }

    private static String columns(String names, Database database) {
        return Arrays.stream(names.split(",")).map(name -> database.escapeObjectName(name.trim(), Column.class)).collect(Collectors.joining(", "));
    }

    private static String table(String schema, String name, Database database) {
        return (schema == null ? "" : database.escapeObjectName(schema, Schema.class) + ".") + database.escapeObjectName(name, Table.class);
    }

    /**
     * The SQL is for the reference database. For another type it is only of use if it gets converted.
     */
    private static boolean canUse(DiffOutputControl control, Database reference, Database comparison) {
        if (comparison == null || Objects.equals(reference.getShortName(), comparison.getShortName())) {
            return true;
        }
        ChangelogOutputOptions options = control.getChangelogOutputOptions();
        return options != null && options.isEnabled() && CrossDatabaseComparison.supports(reference, comparison);
    }

    static RawSQLChange sql(ChangeTarget target, String sql) {
        RawSQLChange change = new RawSQLChange(sql);
        change.setSplitStatements(false);
        change.setStripComments(false);
        change.set(ChangeTarget.ATTRIBUTE, target);
        return change;
    }
}
