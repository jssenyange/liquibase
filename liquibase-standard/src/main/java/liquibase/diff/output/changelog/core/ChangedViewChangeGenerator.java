package liquibase.diff.output.changelog.core;

import liquibase.change.Change;
import liquibase.change.core.CreateViewChange;
import liquibase.change.core.DropViewChange;
import liquibase.change.core.SetTableRemarksChange;
import liquibase.database.Database;
import liquibase.database.core.AbstractPostgresDatabase;
import liquibase.database.core.OracleDatabase;
import liquibase.diff.Difference;
import liquibase.diff.ObjectDifferences;
import liquibase.diff.output.DiffOutputControl;
import liquibase.diff.output.changelog.AbstractChangeGenerator;
import liquibase.diff.output.changelog.ChangeGeneratorChain;
import liquibase.diff.output.changelog.ChangedObjectChangeGenerator;
import liquibase.diff.output.changelog.portable.CatalogQueries;
import liquibase.diff.output.changelog.portable.ChangeTarget;
import liquibase.diff.output.changelog.portable.DefinitionQueries;
import liquibase.diff.output.changelog.portable.ObjectKind;
import liquibase.diff.output.changelog.portable.TargetDatabasePlanner;
import liquibase.structure.DatabaseObject;
import liquibase.structure.core.Column;
import liquibase.structure.core.Table;
import liquibase.structure.core.View;
import liquibase.util.StringUtil;

import java.util.ArrayList;
import java.util.List;

public class ChangedViewChangeGenerator extends AbstractChangeGenerator implements ChangedObjectChangeGenerator {
    @Override
    public int getPriority(Class<? extends DatabaseObject> objectType, Database database) {
        if (View.class.isAssignableFrom(objectType)) {
            return PRIORITY_DEFAULT;
        }
        return PRIORITY_NONE;
    }

    @Override
    public Class<? extends DatabaseObject>[] runAfterTypes() {
        return new Class[]{
                Table.class
        };
    }

    @Override
    public Class<? extends DatabaseObject>[] runBeforeTypes() {
        return null;
    }

    @Override
    public Change[] fixChanged(DatabaseObject changedObject, ObjectDifferences differences, DiffOutputControl control, Database referenceDatabase, final Database comparisonDatabase, ChangeGeneratorChain chain) {
        View view = (View) changedObject;

        CreateViewChange change = createViewChange();
        change.setViewName(view.getName());
        change.setReplaceIfExists(true);
        if (control.getIncludeCatalog()) {
            change.setCatalogName(view.getSchema().getCatalogName());
        }
        if (control.getIncludeSchema()) {
            change.setSchemaName(view.getSchema().getName());
        }
        String selectQuery = AbstractSchemaLogicChangeGenerator.definition(view, control, referenceDatabase);
        boolean fullDefinitionOverridden = false;
        if (selectQuery == null) {
            selectQuery = "COULD NOT DETERMINE VIEW QUERY";
        } else if ((comparisonDatabase instanceof OracleDatabase) && (view.getColumns() != null) && !view.getColumns
            ().isEmpty()) {
            String viewName;
            if ((change.getCatalogName() == null) && (change.getSchemaName() == null)) {
                viewName = comparisonDatabase.escapeObjectName(change.getViewName(), View.class);
            } else {
                viewName = comparisonDatabase.escapeViewName(change.getCatalogName(), change.getSchemaName(), change.getViewName());
            }
            selectQuery = "CREATE OR REPLACE FORCE VIEW " + viewName
                    + " (" + StringUtil.join(view.getColumns(), ", ", obj -> {
                        if ((((Column) obj).getComputed() != null) && ((Column) obj).getComputed()) {
                            return ((Column) obj).getName();
                        } else {
                            return comparisonDatabase.escapeColumnName(null, null, null, ((Column) obj).getName(), false);
                        }
                    }) + ") AS " + selectQuery;
            change.setFullDefinition(true);
            fullDefinitionOverridden = true;

        }
        change.setSelectQuery(selectQuery);
        if (!fullDefinitionOverridden) {
            change.setFullDefinition(view.getContainsFullDefinition());
        }

        List<Change> changes = new ArrayList<>();
        changes.add(change);
        if (control.getChangelogOutputOptions() != null && control.getChangelogOutputOptions().isEnabled() && CatalogQueries.supports(referenceDatabase)) {
            addTarget(changes, change, view, differences, referenceDatabase);
        }

        Difference changedRemarks = differences.getDifference("remarks");
        if (changedRemarks != null) {
            SetTableRemarksChange setRemarksChange = new SetTableRemarksChange();
            if (control.getIncludeCatalog()) {
                setRemarksChange.setCatalogName(view.getSchema().getCatalogName());
            }
            if (control.getIncludeSchema()) {
                setRemarksChange.setSchemaName(view.getSchema().getName());
            }

            setRemarksChange.setTableName(view.getName());
            setRemarksChange.setRemarks(view.getRemarks());

            changes.add(setRemarksChange);
        }


        return changes.toArray(EMPTY_CHANGE);
    }

    private static void addTarget(List<Change> changes, CreateViewChange change, View view, ObjectDifferences differences, Database database) {
        ChangeTarget target = new ChangeTarget(ChangeTarget.Action.REPLACE, ObjectKind.VIEW).in(change.getCatalogName(), change.getSchemaName()).named(view.getName());
        if (differences.isDifferent("definition")) {
            // otherwise it has to be created again because the columns below it changed
            target.upToDateWhen(DefinitionQueries.upToDate(view, target, database));
        }
        target.of(view);
        change.set(ChangeTarget.ATTRIBUTE, target);
        boolean columnsChanged = differences.getComparisonObject() instanceof View old && !keepsColumns(old, view);
        change.set(TargetDatabasePlanner.COLUMNS_CHANGED_ATTRIBUTE, columnsChanged);
        if (database instanceof AbstractPostgresDatabase && columnsChanged) {
            // PostgreSQL only replaces a view if that does no more than add columns at the end
            DropViewChange drop = new DropViewChange();
            drop.setCatalogName(change.getCatalogName());
            drop.setSchemaName(change.getSchemaName());
            drop.setViewName(view.getName());
            drop.setIfExists(true);
            drop.set(ChangeTarget.ATTRIBUTE, target);
            changes.add(0, drop);
            change.setReplaceIfExists(false);
        }
    }

    private static boolean keepsColumns(View old, View view) {
        List<Column> before = old.getColumns();
        List<Column> after = view.getColumns();
        if (after.size() < before.size()) {
            return false;
        }
        for (int i = 0; i < before.size(); i++) {
            if (!before.get(i).getName().equals(after.get(i).getName())
                    || !String.valueOf(before.get(i).getType()).equals(String.valueOf(after.get(i).getType()))) {
                return false;
            }
        }
        return true;
    }

    protected CreateViewChange createViewChange() {
        return new CreateViewChange();
    }

}
