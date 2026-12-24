package liquibase.diff.output.changelog.portable;

import liquibase.database.Database;
import liquibase.database.core.MySQLDatabase;
import liquibase.precondition.Precondition;
import liquibase.precondition.core.*;

import java.util.List;
import java.util.Objects;
import java.util.function.Function;

/**
 * Creates the precondition that lets a changeset run only when there is something for it to do.
 */
public class ChangeSetGuardFactory {

    private final List<Database> databases;
    private final boolean formattedSql;

    /**
     * @param databases    the databases the changelog is for
     * @param formattedSql whether the changelog is a formatted SQL file, which can only hold single-line SQL checks
     */
    public ChangeSetGuardFactory(List<Database> databases, boolean formattedSql) {
        this.databases = databases;
        this.formattedSql = formattedSql;
    }

    /**
     * @return the guard, or null if none can be written for this change
     */
    public PreconditionContainer guard(ChangeTarget target) {
        if (target.getAction() == ChangeTarget.Action.LOAD) {
            return emptyTable(target);
        }
        if (target.getUpToDateQuery() != null) {
            return sqlCheck("0", database -> target.getUpToDateQuery());
        }
        boolean shouldExist = target.getAction() != ChangeTarget.Action.CREATE;
        // on MySQL the precondition for unique constraints never finds one, unless it is told the catalog
        boolean unreliable = target.getKind() == ObjectKind.UNIQUE_CONSTRAINT && target.getName() != null && databases.stream().anyMatch(MySQLDatabase.class::isInstance);
        Precondition exists = formattedSql || unreliable ? null : existingPrecondition(target);
        if (exists != null) {
            return container(shouldExist ? exists : not(exists));
        }
        return sqlCheck(shouldExist ? "1" : "0", database -> CatalogQueries.exists(target, database));
    }

    /**
     * @return a guard that passes when the row isn't there yet
     */
    public PreconditionContainer guard(RowGuard row, int occurrence) {
        return sqlCheck("0", database -> row.missingQuery(database, occurrence, formattedSql));
    }

    /**
     * @return a guard that passes when the query returns the expected result, or null if a database has no query
     */
    public PreconditionContainer sqlCheck(String expectedResult, Function<Database, String> queryFor) {
        List<String> queries = databases.stream().map(queryFor).toList();
        if (queries.isEmpty() || queries.stream().anyMatch(Objects::isNull)) {
            return null;
        }
        if (queries.stream().distinct().count() == 1) {
            return container(check(expectedResult, queries.get(0)));
        }
        // "or" stops at the first match and "and" at the first mismatch, so only the query for the database that the
        // changelog runs on is executed
        OrPrecondition anyDatabase = new OrPrecondition();
        for (int i = 0; i < queries.size(); i++) {
            DBMSPrecondition dbms = new DBMSPrecondition();
            dbms.setType(databases.get(i).getShortName());
            AndPrecondition both = new AndPrecondition();
            both.addNestedPrecondition(dbms);
            both.addNestedPrecondition(check(expectedResult, queries.get(i)));
            anyDatabase.addNestedPrecondition(both);
        }
        return container(anyDatabase);
    }

    private PreconditionContainer emptyTable(ChangeTarget target) {
        if (formattedSql) {
            return sqlCheck("0", database -> "SELECT COUNT(*) FROM "
                    + database.escapeTableName(target.getCatalogName(), target.getSchemaName(), target.getTableName()));
        }
        TableIsEmptyPrecondition empty = new TableIsEmptyPrecondition();
        empty.setCatalogName(target.getCatalogName());
        empty.setSchemaName(target.getSchemaName());
        empty.setTableName(target.getTableName());
        return container(empty);
    }

    private static Precondition existingPrecondition(ChangeTarget target) {
        String catalog = target.getCatalogName();
        String schema = target.getSchemaName();
        String table = target.getTableName();
        switch (target.getKind()) {
            case TABLE -> {
                TableExistsPrecondition exists = new TableExistsPrecondition();
                exists.setCatalogName(catalog);
                exists.setSchemaName(schema);
                exists.setTableName(table);
                return exists;
            }
            case VIEW -> {
                ViewExistsPrecondition exists = new ViewExistsPrecondition();
                exists.setCatalogName(catalog);
                exists.setSchemaName(schema);
                exists.setViewName(target.getName());
                return exists;
            }
            case SEQUENCE -> {
                SequenceExistsPrecondition exists = new SequenceExistsPrecondition();
                exists.setCatalogName(catalog);
                exists.setSchemaName(schema);
                exists.setSequenceName(target.getName());
                return exists;
            }
            case COLUMN -> {
                return columnExists(target);
            }
            case INDEX -> {
                IndexExistsPrecondition exists = new IndexExistsPrecondition();
                exists.setCatalogName(catalog);
                exists.setSchemaName(schema);
                exists.setTableName(table);
                exists.setIndexName(target.getName());
                if (target.getName() == null) {
                    exists.setColumnNames(String.join(",", target.getColumns()));
                }
                return exists;
            }
            case PRIMARY_KEY -> {
                // by table only: a table can have just one, whatever it is called
                PrimaryKeyExistsPrecondition exists = new PrimaryKeyExistsPrecondition();
                exists.setCatalogName(catalog);
                exists.setSchemaName(schema);
                exists.setTableName(table);
                return exists;
            }
            case FOREIGN_KEY -> {
                ForeignKeyExistsPrecondition exists = new ForeignKeyExistsPrecondition();
                exists.setCatalogName(catalog);
                exists.setSchemaName(schema);
                exists.setForeignKeyTableName(table);
                exists.setForeignKeyName(target.getName());
                return exists;
            }
            case UNIQUE_CONSTRAINT -> {
                UniqueConstraintExistsPrecondition exists = new UniqueConstraintExistsPrecondition();
                exists.setCatalogName(catalog);
                exists.setSchemaName(schema);
                exists.setTableName(table);
                exists.setConstraintName(target.getName());
                if (target.getName() == null) {
                    exists.setColumnNames(String.join(",", target.getColumns()));
                }
                return exists;
            }
            default -> {
                return null;
            }
        }
    }

    private static Precondition columnExists(ChangeTarget target) {
        List<Precondition> columns = target.getColumns().stream().map(name -> {
            ColumnExistsPrecondition exists = new ColumnExistsPrecondition();
            exists.setCatalogName(target.getCatalogName());
            exists.setSchemaName(target.getSchemaName());
            exists.setTableName(target.getTableName());
            exists.setColumnName(name);
            return (Precondition) exists;
        }).toList();
        if (columns.size() == 1) {
            return columns.get(0);
        }
        OrPrecondition any = new OrPrecondition();
        columns.forEach(any::addNestedPrecondition);
        return any;
    }

    private static Precondition not(Precondition precondition) {
        NotPrecondition not = new NotPrecondition();
        not.addNestedPrecondition(precondition);
        return not;
    }

    private static SqlPrecondition check(String expectedResult, String sql) {
        SqlPrecondition check = new SqlPrecondition();
        check.setExpectedResult(expectedResult);
        check.setSql(sql);
        return check;
    }

    private static PreconditionContainer container(Precondition precondition) {
        PreconditionContainer container = new PreconditionContainer();
        container.setOnFail(PreconditionContainer.FailOption.MARK_RAN);
        container.addNestedPrecondition(precondition);
        return container;
    }
}
