package liquibase.diff.output.changelog.portable;

import liquibase.change.AddColumnConfig;
import liquibase.change.Change;
import liquibase.change.ColumnConfig;
import liquibase.change.core.*;
import liquibase.structure.DatabaseObject;
import lombok.Getter;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.stream.Collectors;

/**
 * Describes which object a change acts on and what it does to it. Both the changeset id and its guard are derived from
 * this, so they always agree on what the changeset is about.
 */
@Getter
public class ChangeTarget {

    /**
     * Attribute that generators of plain SQL set on their change, because the SQL itself doesn't say what it creates.
     */
    public static final String ATTRIBUTE = "changelogTarget";

    public enum Action {
        /** Creates the object: only valid when it doesn't exist. */
        CREATE,
        /** Changes an existing object. */
        ALTER,
        /** Replaces an existing object with a new definition. */
        REPLACE,
        /** Removes an existing object. */
        DROP,
        /** Sets the comment on an object. */
        REMARKS,
        /** Inserts one row. */
        INSERT,
        /** Loads the rows of a table from a file. */
        LOAD
    }

    private final Action action;
    private final ObjectKind kind;
    private String catalogName;
    private String schemaName;
    private String tableName;
    private String name;
    private List<String> columns = Collections.emptyList();
    private String referencedTableName;
    /** Comma separated argument types. Only set for PostgreSQL routines, whose names can be overloaded. */
    private String signature;
    /** Query that returns 1 when the object already has the definition it is being replaced with, else 0. */
    private String upToDateQuery;
    /** What it is about, or null. */
    private DatabaseObject object;

    public ChangeTarget(Action action, ObjectKind kind) {
        this.action = action;
        this.kind = kind;
    }

    public ChangeTarget in(String catalogName, String schemaName) {
        this.catalogName = catalogName;
        this.schemaName = schemaName;
        return this;
    }

    public ChangeTarget on(String tableName) {
        this.tableName = tableName;
        return this;
    }

    public ChangeTarget named(String name) {
        this.name = name;
        return this;
    }

    public ChangeTarget withColumns(List<String> columns) {
        this.columns = columns;
        return this;
    }

    public ChangeTarget withColumns(String commaSeparated) {
        return withColumns(commaSeparated == null ? Collections.emptyList() : Arrays.asList(commaSeparated.trim().split("\\s*,\\s*")));
    }

    public ChangeTarget references(String tableName) {
        this.referencedTableName = tableName;
        return this;
    }

    public ChangeTarget withSignature(String signature) {
        this.signature = signature;
        return this;
    }

    public ChangeTarget upToDateWhen(String query) {
        this.upToDateQuery = query;
        return this;
    }

    public ChangeTarget of(DatabaseObject object) {
        this.object = object;
        return this;
    }

    /**
     * @return a copy that doesn't know when the object is up to date
     */
    public ChangeTarget withoutQuery() {
        return as(action).upToDateWhen(null);
    }

    /**
     * @return the object in words, such as "trigger audit on orders"
     */
    public String describe() {
        String type = kind.name().toLowerCase(Locale.ROOT).replace('_', ' ');
        String subject = name != null ? name : String.join(", ", columns);
        return type + " " + subject + (signature == null ? "" : "(" + signature + ")") + (tableName == null || tableName.equals(name) ? "" : " on " + tableName);
    }

    /**
     * @return what the change acts on, or null for a change this class doesn't know
     */
    public static ChangeTarget of(Change change) {
        ChangeTarget declared = change.get(ATTRIBUTE, ChangeTarget.class);
        if (declared != null) {
            return declared;
        }

        if (change instanceof CreateTableChange c) {
            return table(Action.CREATE, c.getCatalogName(), c.getSchemaName(), c.getTableName());
        } else if (change instanceof DropTableChange c) {
            return table(Action.DROP, c.getCatalogName(), c.getSchemaName(), c.getTableName());
        } else if (change instanceof SetTableRemarksChange c) {
            return table(Action.REMARKS, c.getCatalogName(), c.getSchemaName(), c.getTableName());
        } else if (change instanceof CreateViewChange c) {
            return new ChangeTarget(Action.CREATE, ObjectKind.VIEW).in(c.getCatalogName(), c.getSchemaName()).named(c.getViewName());
        } else if (change instanceof DropViewChange c) {
            return new ChangeTarget(Action.DROP, ObjectKind.VIEW).in(c.getCatalogName(), c.getSchemaName()).named(c.getViewName());
        } else if (change instanceof CreateSequenceChange c) {
            return new ChangeTarget(Action.CREATE, ObjectKind.SEQUENCE).in(c.getCatalogName(), c.getSchemaName()).named(c.getSequenceName());
        } else if (change instanceof AlterSequenceChange c) {
            return new ChangeTarget(Action.ALTER, ObjectKind.SEQUENCE).in(c.getCatalogName(), c.getSchemaName()).named(c.getSequenceName());
        } else if (change instanceof DropSequenceChange c) {
            return new ChangeTarget(Action.DROP, ObjectKind.SEQUENCE).in(c.getCatalogName(), c.getSchemaName()).named(c.getSequenceName());
        } else if (change instanceof CreateProcedureChange c) {
            return new ChangeTarget(Action.CREATE, ObjectKind.PROCEDURE).in(c.getCatalogName(), c.getSchemaName()).named(c.getProcedureName());
        } else if (change instanceof DropProcedureChange c) {
            return new ChangeTarget(Action.DROP, ObjectKind.PROCEDURE).in(c.getCatalogName(), c.getSchemaName()).named(c.getProcedureName());
        }

        ChangeTarget constraint = ofConstraintOrIndex(change);
        return constraint != null ? constraint : ofColumnOrData(change);
    }

    private static ChangeTarget ofConstraintOrIndex(Change change) {
        if (change instanceof CreateIndexChange c) {
            return new ChangeTarget(Action.CREATE, ObjectKind.INDEX).in(c.getCatalogName(), c.getSchemaName()).on(c.getTableName())
                    .named(c.getIndexName()).withColumns(names(c.getColumns()));
        } else if (change instanceof DropIndexChange c) {
            return new ChangeTarget(Action.DROP, ObjectKind.INDEX).in(c.getCatalogName(), c.getSchemaName()).on(c.getTableName())
                    .named(c.getIndexName());
        } else if (change instanceof AddPrimaryKeyChange c) {
            return new ChangeTarget(Action.CREATE, ObjectKind.PRIMARY_KEY).in(c.getCatalogName(), c.getSchemaName()).on(c.getTableName())
                    .named(c.getConstraintName()).withColumns(c.getColumnNames());
        } else if (change instanceof DropPrimaryKeyChange c) {
            return new ChangeTarget(Action.DROP, ObjectKind.PRIMARY_KEY).in(c.getCatalogName(), c.getSchemaName()).on(c.getTableName())
                    .named(c.getConstraintName());
        } else if (change instanceof AddForeignKeyConstraintChange c) {
            return new ChangeTarget(Action.CREATE, ObjectKind.FOREIGN_KEY).in(c.getBaseTableCatalogName(), c.getBaseTableSchemaName())
                    .on(c.getBaseTableName()).named(c.getConstraintName()).withColumns(c.getBaseColumnNames())
                    .references(c.getReferencedTableName());
        } else if (change instanceof DropForeignKeyConstraintChange c) {
            return new ChangeTarget(Action.DROP, ObjectKind.FOREIGN_KEY).in(c.getBaseTableCatalogName(), c.getBaseTableSchemaName())
                    .on(c.getBaseTableName()).named(c.getConstraintName());
        } else if (change instanceof AddUniqueConstraintChange c) {
            return new ChangeTarget(Action.CREATE, ObjectKind.UNIQUE_CONSTRAINT).in(c.getCatalogName(), c.getSchemaName())
                    .on(c.getTableName()).named(c.getConstraintName()).withColumns(c.getColumnNames());
        } else if (change instanceof DropUniqueConstraintChange c) {
            return new ChangeTarget(Action.DROP, ObjectKind.UNIQUE_CONSTRAINT).in(c.getCatalogName(), c.getSchemaName())
                    .on(c.getTableName()).named(c.getConstraintName());
        }
        return null;
    }

    private static ChangeTarget ofColumnOrData(Change change) {
        if (change instanceof AddColumnChange c) {
            return column(Action.CREATE, c.getCatalogName(), c.getSchemaName(), c.getTableName(), null)
                    .withColumns(c.getColumns().stream().map(AddColumnConfig::getName).collect(Collectors.toList()));
        } else if (change instanceof DropColumnChange c) {
            List<String> dropped = c.getColumnName() != null ? List.of(c.getColumnName()) : names(c.getColumns());
            return column(Action.DROP, c.getCatalogName(), c.getSchemaName(), c.getTableName(), null).withColumns(dropped);
        } else if (change instanceof RenameColumnChange c) {
            return column(Action.ALTER, c.getCatalogName(), c.getSchemaName(), c.getTableName(), c.getOldColumnName());
        } else if (change instanceof ModifyDataTypeChange c) {
            return column(Action.ALTER, c.getCatalogName(), c.getSchemaName(), c.getTableName(), c.getColumnName());
        } else if (change instanceof AddNotNullConstraintChange c) {
            return column(Action.ALTER, c.getCatalogName(), c.getSchemaName(), c.getTableName(), c.getColumnName());
        } else if (change instanceof DropNotNullConstraintChange c) {
            return column(Action.ALTER, c.getCatalogName(), c.getSchemaName(), c.getTableName(), c.getColumnName());
        } else if (change instanceof AddDefaultValueChange c) {
            return column(Action.ALTER, c.getCatalogName(), c.getSchemaName(), c.getTableName(), c.getColumnName());
        } else if (change instanceof DropDefaultValueChange c) {
            return column(Action.ALTER, c.getCatalogName(), c.getSchemaName(), c.getTableName(), c.getColumnName());
        } else if (change instanceof AddAutoIncrementChange c) {
            return column(Action.ALTER, c.getCatalogName(), c.getSchemaName(), c.getTableName(), c.getColumnName());
        } else if (change instanceof SetColumnRemarksChange c) {
            return column(Action.REMARKS, c.getCatalogName(), c.getSchemaName(), c.getTableName(), c.getColumnName());
        } else if (change instanceof LoadDataChange c) {
            return new ChangeTarget(Action.LOAD, ObjectKind.ROW).in(c.getCatalogName(), c.getSchemaName()).on(c.getTableName());
        } else if (change instanceof InsertDataChange c) {
            return new ChangeTarget(Action.INSERT, ObjectKind.ROW).in(c.getCatalogName(), c.getSchemaName()).on(c.getTableName());
        }
        return null;
    }

    private static ChangeTarget table(Action action, String catalogName, String schemaName, String tableName) {
        return new ChangeTarget(action, ObjectKind.TABLE).in(catalogName, schemaName).on(tableName).named(tableName);
    }

    private static ChangeTarget column(Action action, String catalogName, String schemaName, String tableName, String columnName) {
        ChangeTarget target = new ChangeTarget(action, ObjectKind.COLUMN).in(catalogName, schemaName).on(tableName);
        return columnName == null ? target : target.withColumns(List.of(columnName));
    }

    private static List<String> names(List<? extends ColumnConfig> columns) {
        return columns.stream().map(ColumnConfig::getName).collect(Collectors.toList());
    }

    /**
     * @return a copy of this target with another action
     */
    public ChangeTarget as(Action action) {
        return new ChangeTarget(action, kind).in(catalogName, schemaName).on(tableName).named(name).withColumns(columns)
                .references(referencedTableName).withSignature(signature).upToDateWhen(upToDateQuery).of(object);
    }

    /**
     * @return the table or view this change belongs to
     */
    public String getRelationName() {
        return tableName != null ? tableName : name;
    }
}
