package liquibase.diff.output.changelog.core;

import liquibase.change.core.RawSQLChange;
import liquibase.database.Database;
import liquibase.database.core.AbstractPostgresDatabase;
import liquibase.database.core.MariaDBDatabase;
import liquibase.database.core.MySQLDatabase;
import liquibase.diff.output.DiffOutputControl;
import liquibase.diff.output.changelog.AbstractChangeGenerator;
import liquibase.diff.output.changelog.portable.ChangeTarget;
import liquibase.diff.output.changelog.portable.MysqlViews;
import liquibase.structure.DatabaseObject;
import liquibase.structure.core.Catalog;
import liquibase.structure.core.Schema;
import liquibase.structure.core.Table;
import liquibase.structure.core.Trigger;
import liquibase.structure.core.View;

/**
 * What the generators of plain SQL for triggers, types, routines and check constraints have in common.
 */
abstract class AbstractSchemaLogicChangeGenerator extends AbstractChangeGenerator {

    /**
     * Creates a change that runs one statement exactly as it is.
     */
    protected static RawSQLChange sql(ChangeTarget target, String sql) {
        RawSQLChange change = new RawSQLChange(sql);
        change.setSplitStatements(false);
        change.setStripComments(false);
        change.set(ChangeTarget.ATTRIBUTE, target);
        return change;
    }

    protected static ChangeTarget in(ChangeTarget target, DatabaseObject object, DiffOutputControl control) {
        return target.of(object).in(control.getIncludeCatalog() ? object.getSchema().getCatalogName() : null,
                control.getIncludeSchema() ? object.getSchema().getName() : null);
    }

    protected static String dropCheck(Database database) {
        return database instanceof MySQLDatabase && !(database instanceof MariaDBDatabase) ? " DROP CHECK " : " DROP CONSTRAINT ";
    }

    /**
     * @return the source of a view as it should be in the changelog
     */
    static String definition(View view, DiffOutputControl control, Database database) {
        boolean portable = control.getChangelogOutputOptions() != null && control.getChangelogOutputOptions().isEnabled();
        return portable && database instanceof MySQLDatabase && !control.getIncludeCatalog() ? MysqlViews.definitionWithoutOwnCatalog(view) : view.getDefinition();
    }

    /**
     * @return the name as a DROP statement needs it, which on PostgreSQL includes the table or the argument types
     */
    protected static String nameToDrop(ChangeTarget target, DatabaseObject object, DiffOutputControl control, Database database) {
        if (!(database instanceof AbstractPostgresDatabase)) {
            return escape(target.getName(), object.getClass(), object, control, database);
        } else if (object instanceof Trigger trigger) {
            return database.escapeObjectName(target.getName(), Trigger.class) + " ON " + escape(trigger.getTableName(), Table.class, object, control, database);
        } else if (target.getSignature() != null) {
            return escape(target.getName(), object.getClass(), object, control, database) + "(" + target.getSignature() + ")";
        }
        return escape(target.getName(), object.getClass(), object, control, database);
    }

    /**
     * Writes a name for use in SQL, with its schema only when the changelog includes schemas.
     */
    protected static String escape(String name, Class<? extends DatabaseObject> type, DatabaseObject owner, DiffOutputControl control, Database database) {
        String escaped = database.escapeObjectName(name, type);
        if (database instanceof MySQLDatabase) {
            return control.getIncludeCatalog() ? database.escapeObjectName(owner.getSchema().getCatalogName(), Catalog.class) + "." + escaped : escaped;
        }
        return control.getIncludeSchema() ? database.escapeObjectName(owner.getSchema().getName(), Schema.class) + "." + escaped : escaped;
    }
}
