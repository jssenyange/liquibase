package liquibase.diff.output.changelog.portable;

import liquibase.database.Database;
import liquibase.database.core.AbstractPostgresDatabase;
import liquibase.database.core.MSSQLDatabase;
import liquibase.database.core.MySQLDatabase;

/**
 * Writes queries that return 1 when an object exists and 0 when it doesn't, using the database's own catalog. They are
 * for objects that Liquibase has no precondition for, and for formatted SQL, which supports few preconditions.
 * <p>
 * Every query is a single line, because formatted SQL can't hold a precondition that spans several.
 */
public final class CatalogQueries {

    /** Filled in by Liquibase when the changelog runs, so the check looks where the objects are created. */
    private static final String DEFAULT_SCHEMA = "${database.defaultSchemaName}";

    private CatalogQueries() {
    }

    public static boolean supports(Database database) {
        return database instanceof MSSQLDatabase || database instanceof AbstractPostgresDatabase || database instanceof MySQLDatabase;
    }

    /**
     * @return the query, or null if the object can't be looked up in this database
     */
    public static String exists(ChangeTarget target, Database database) {
        return exists(target, database, null);
    }

    /**
     * @param condition what else must be true for the object in the catalog, or null
     */
    static String exists(ChangeTarget target, Database database, String condition) {
        String rows;
        if (target.getKind() == ObjectKind.COLUMN_DEFAULT) {
            rows = column(target, target.getColumns().get(0), database);
            rows = rows == null ? null : rows + (database instanceof MSSQLDatabase ? " AND (c.default_object_id <> 0 OR c.is_computed = 1)"
                    : database instanceof MySQLDatabase ? " AND (column_default IS NOT NULL OR extra LIKE '%GENERATED%')" : " AND a.atthasdef");
        } else if (target.getKind() == ObjectKind.COLUMN) {
            StringBuilder all = new StringBuilder();
            for (String column : target.getColumns()) {
                String one = column(target, column, database);
                if (one == null) {
                    return null;
                }
                all.append(all.isEmpty() ? "" : " UNION ALL ").append(one);
            }
            rows = all.isEmpty() ? null : all.toString();
        } else if (database instanceof MSSQLDatabase) {
            rows = mssql(target);
        } else if (database instanceof AbstractPostgresDatabase) {
            rows = postgres(target);
        } else if (database instanceof MySQLDatabase) {
            rows = mysql(target);
        } else {
            rows = null;
        }
        return rows == null ? null : "SELECT CASE WHEN EXISTS (" + rows + (condition == null ? "" : " AND " + condition) + ") THEN 1 ELSE 0 END";
    }

    private static String column(ChangeTarget target, String column, Database database) {
        if (database instanceof MSSQLDatabase) {
            return "SELECT 1 FROM sys.columns c JOIN sys.objects o ON o.object_id = c.object_id WHERE o.name = " + literal(target.getTableName())
                    + mssqlSchema("o", target) + " AND c.name = " + literal(column);
        } else if (database instanceof AbstractPostgresDatabase) {
            return "SELECT 1 FROM pg_attribute a JOIN pg_class t ON t.oid = a.attrelid JOIN pg_namespace n ON n.oid = t.relnamespace WHERE "
                    + same("t.relname", target.getTableName()) + postgresSchema(target) + " AND " + same("a.attname", column) + " AND NOT a.attisdropped";
        } else if (database instanceof MySQLDatabase) {
            return "SELECT 1 FROM information_schema.columns WHERE table_schema = " + mysqlSchema(target) + " AND table_name = "
                    + literal(target.getTableName()) + " AND column_name = " + literal(column);
        }
        return null;
    }

    private static String mssql(ChangeTarget target) {
        return switch (target.getKind()) {
            case TABLE -> mssqlObject(target, "'U'");
            case VIEW -> mssqlObject(target, "'V'");
            case SEQUENCE -> mssqlObject(target, "'SO'");
            case PROCEDURE -> mssqlObject(target, "'P', 'PC'");
            case FUNCTION -> mssqlObject(target, "'FN', 'IF', 'TF', 'FS', 'FT', 'AF'");
            case TRIGGER -> mssqlObject(target, "'TR', 'TA'");
            case CHECK_CONSTRAINT -> mssqlObject(target, "'C'");
            case FOREIGN_KEY -> mssqlObject(target, "'F'");
            case UNIQUE_CONSTRAINT -> target.getName() == null ? null : mssqlObject(target, "'UQ'");
            case PRIMARY_KEY -> "SELECT 1 FROM sys.objects o WHERE OBJECT_NAME(o.parent_object_id) = " + literal(target.getTableName())
                    + mssqlSchema("o", target) + " AND o.type = 'PK'";
            case TYPE -> "SELECT 1 FROM sys.types o WHERE o.name = " + literal(target.getName()) + mssqlSchema("o", target)
                    + " AND o.is_user_defined = 1";
            case INDEX -> "SELECT 1 FROM sys.indexes i JOIN sys.objects o ON o.object_id = i.object_id WHERE i.name = " + literal(target.getName())
                    + " AND o.name = " + literal(target.getTableName()) + mssqlSchema("o", target);
            default -> null;
        };
    }

    private static String mssqlObject(ChangeTarget target, String types) {
        return "SELECT 1 FROM sys.objects o WHERE o.name = " + literal(target.getName()) + mssqlSchema("o", target) + " AND o.type IN (" + types + ")";
    }

    private static String mssqlSchema(String alias, ChangeTarget target) {
        return " AND SCHEMA_NAME(" + alias + ".schema_id) = " + schemaLiteral(target);
    }

    private static String postgres(ChangeTarget target) {
        return switch (target.getKind()) {
            case TABLE -> postgresRelation(target, "'r', 'p', 'f'");
            case VIEW -> postgresRelation(target, "'v', 'm'");
            case SEQUENCE -> postgresRelation(target, "'S'");
            case INDEX -> postgresRelation(target, "'i', 'I'");
            case PRIMARY_KEY -> postgresConstraint(target, "p", false);
            case FOREIGN_KEY -> postgresConstraint(target, "f", true);
            case CHECK_CONSTRAINT -> postgresConstraint(target, "c", true);
            case UNIQUE_CONSTRAINT -> target.getName() == null ? null : postgresConstraint(target, "u", true);
            case TYPE -> "SELECT 1 FROM pg_type t JOIN pg_namespace n ON n.oid = t.typnamespace WHERE " + same("t.typname", target.getName())
                    + postgresSchema(target) + " AND t.typtype IN ('e', 'd', 'c')";
            case TYPE_VALUE -> "SELECT 1 FROM pg_enum e JOIN pg_type t ON t.oid = e.enumtypid JOIN pg_namespace n ON n.oid = t.typnamespace WHERE "
                    + same("t.typname", target.getTableName()) + postgresSchema(target) + " AND e.enumlabel = " + literal(target.getName());
            case TRIGGER -> "SELECT 1 FROM pg_trigger g JOIN pg_class t ON t.oid = g.tgrelid JOIN pg_namespace n ON n.oid = t.relnamespace WHERE "
                    + same("g.tgname", target.getName()) + " AND " + same("t.relname", target.getTableName()) + postgresSchema(target)
                    + " AND NOT g.tgisinternal";
            case FUNCTION, PROCEDURE -> "SELECT 1 FROM pg_proc p JOIN pg_namespace n ON n.oid = p.pronamespace WHERE "
                    + same("p.proname", target.getName()) + postgresSchema(target)
                    + (target.getSignature() == null ? "" : " AND oidvectortypes(p.proargtypes) = " + literal(target.getSignature()));
            default -> null;
        };
    }

    private static String postgresRelation(ChangeTarget target, String kinds) {
        return "SELECT 1 FROM pg_class t JOIN pg_namespace n ON n.oid = t.relnamespace WHERE " + same("t.relname", target.getName())
                + postgresSchema(target) + " AND t.relkind IN (" + kinds + ")";
    }

    private static String postgresConstraint(ChangeTarget target, String type, boolean byName) {
        return "SELECT 1 FROM pg_constraint c JOIN pg_class t ON t.oid = c.conrelid JOIN pg_namespace n ON n.oid = t.relnamespace WHERE "
                + same("t.relname", target.getTableName()) + postgresSchema(target) + " AND c.contype = '" + type + "'"
                + (byName ? " AND " + same("c.conname", target.getName()) : "");
    }

    private static String postgresSchema(ChangeTarget target) {
        return " AND n.nspname = " + schemaLiteral(target);
    }

    private static String mysql(ChangeTarget target) {
        String schema = mysqlSchema(target);
        return switch (target.getKind()) {
            case TABLE -> "SELECT 1 FROM information_schema.tables WHERE table_schema = " + schema + " AND table_name = " + literal(target.getName())
                    + " AND table_type = 'BASE TABLE'";
            case VIEW -> "SELECT 1 FROM information_schema.views WHERE table_schema = " + schema + " AND table_name = " + literal(target.getName());
            case INDEX -> "SELECT 1 FROM information_schema.statistics WHERE table_schema = " + schema + " AND table_name = "
                    + literal(target.getTableName()) + " AND index_name = " + literal(target.getName());
            case PRIMARY_KEY -> mysqlConstraint(target, "PRIMARY KEY", false);
            case FOREIGN_KEY -> mysqlConstraint(target, "FOREIGN KEY", true);
            case CHECK_CONSTRAINT -> mysqlConstraint(target, "CHECK", true);
            case UNIQUE_CONSTRAINT -> target.getName() == null ? null : mysqlConstraint(target, "UNIQUE", true);
            case TRIGGER -> "SELECT 1 FROM information_schema.triggers WHERE trigger_schema = " + schema + " AND trigger_name = " + literal(target.getName());
            case PROCEDURE, FUNCTION -> "SELECT 1 FROM information_schema.routines WHERE routine_schema = " + schema + " AND routine_type = '"
                    + target.getKind().name() + "' AND routine_name = " + literal(target.getName());
            default -> null;
        };
    }

    private static String mysqlConstraint(ChangeTarget target, String type, boolean byName) {
        return "SELECT 1 FROM information_schema.table_constraints WHERE table_schema = " + mysqlSchema(target) + " AND table_name = "
                + literal(target.getTableName()) + " AND constraint_type = '" + type + "'"
                + (byName ? " AND constraint_name = " + literal(target.getName()) : "");
    }

    private static String mysqlSchema(ChangeTarget target) {
        String schema = target.getCatalogName() != null ? target.getCatalogName() : target.getSchemaName();
        return schema == null ? "DATABASE()" : literal(schema);
    }

    private static String schemaLiteral(ChangeTarget target) {
        return literal(target.getSchemaName() == null ? DEFAULT_SCHEMA : target.getSchemaName());
    }

    /**
     * PostgreSQL stores unquoted names in lower case, and whether Liquibase quotes one depends on the name.
     */
    private static String same(String column, String name) {
        return "lower(" + column + ") = lower(" + literal(name) + ")";
    }

    static String literal(String value) {
        return "'" + value.replace("'", "''") + "'";
    }
}
