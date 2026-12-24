package liquibase.diff.output.changelog.portable;

import liquibase.database.Database;
import liquibase.database.ObjectQuotingStrategy;
import liquibase.database.core.AbstractPostgresDatabase;
import liquibase.database.core.MSSQLDatabase;
import liquibase.database.core.MySQLDatabase;
import liquibase.snapshot.jvm.CheckConstraintSnapshotGenerator;
import liquibase.snapshot.jvm.RoutineSnapshotGenerator;
import liquibase.snapshot.jvm.TriggerSnapshotGenerator;
import liquibase.structure.core.*;
import liquibase.util.CreateStatement;
import liquibase.util.SqlTokens;

import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;

/**
 * Writes queries that tell whether an object already has the definition that a changeset would give it.
 * <p>
 * They compare a hash that leaves out what comes before the object's name, because databases keep or write that part in
 * their own way. When in doubt they say it doesn't: replacing an object with the same definition is harmless, while wrongly
 * skipping a change isn't.
 */
public final class DefinitionQueries {

    private DefinitionQueries() {
    }

    /**
     * @param logic     the object as it should become
     * @param statement the statement that creates it
     * @return the query, or null if the definition can't be compared
     */
    public static String upToDate(StoredDatabaseLogic<?> logic, ChangeTarget target, String statement, Database database) {
        String condition = null;
        if (database instanceof MSSQLDatabase) {
            condition = mssqlDefinition(CreateStatement.parse(statement, database).fromName());
            if (condition != null) {
                condition += mssqlProperty("ExecIsQuotedIdentOn", !Boolean.FALSE.equals(logic.getAttribute("quotedIdentifier", Boolean.class)))
                        + mssqlProperty("ExecIsAnsiNullsOn", !Boolean.FALSE.equals(logic.getAttribute("ansiNulls", Boolean.class)));
                if (logic instanceof Trigger trigger) {
                    condition += mssqlProperty("ExecIsTriggerDisabled", trigger.isDisabled());
                }
            }
        } else if (database instanceof AbstractPostgresDatabase) {
            condition = postgresDefinition(logic, CreateStatement.parse(logic.getBody(), database).afterName());
        } else if (database instanceof MySQLDatabase) {
            condition = mysqlDefinition(logic);
        }
        return condition == null ? null : CatalogQueries.exists(target, database, condition);
    }

    public static String upToDate(View view, ChangeTarget target, Database database) {
        String definition = view.getDefinition();
        String condition = null;
        if (definition == null) {
            return null;
        } else if (database instanceof MSSQLDatabase) {
            condition = Boolean.TRUE.equals(view.getContainsFullDefinition())
                    ? mssqlDefinition(CreateStatement.parse(definition, database).fromName())
                    : mssqlDefinition(nameInUpdate(view, database) + " AS " + definition);
        } else if (database instanceof AbstractPostgresDatabase) {
            condition = "md5(btrim(pg_get_viewdef(t.oid), ' ' || chr(10))) = '" + md5(definition.trim()) + "'";
        } else if (database instanceof MySQLDatabase) {
            condition = "MD5(REPLACE(view_definition, CONCAT('`', table_schema, '`.'), '')) = '"
                    + md5(definition.replace("`" + view.getSchema().getCatalogName() + "`.", "")) + "'";
        }
        return condition == null ? null : CatalogQueries.exists(target, database, condition);
    }

    /**
     * @return the name as it is written when the changelog runs, which is quoted only if it has to be
     */
    private static String nameInUpdate(View view, Database database) {
        ObjectQuotingStrategy strategy = database.getObjectQuotingStrategy();
        try {
            database.setObjectQuotingStrategy(ObjectQuotingStrategy.LEGACY);
            return database.escapeObjectName(view.getName(), View.class);
        } finally {
            database.setObjectQuotingStrategy(strategy);
        }
    }

    public static String upToDate(CheckConstraint constraint, ChangeTarget target, Database database) {
        String condition = null;
        if (database instanceof AbstractPostgresDatabase) {
            condition = "md5(rtrim(pg_get_constraintdef(c.oid, true), chr(10))) = '" + md5(constraint.getBody()) + "'";
        } else if (database instanceof MSSQLDatabase && constraint.getBody().startsWith("CHECK (") && constraint.isTrusted()) {
            condition = mssqlDefinition(constraint.getBody().substring("CHECK ".length()))
                    + mssqlProperty("CnstIsDisabled", constraint.isDisabled()) + mssqlProperty("CnstIsNotTrusted", false);
        }
        String fingerprint = constraint.getAttribute(RoutineSnapshotGenerator.FINGERPRINT, String.class);
        if (database instanceof MySQLDatabase && fingerprint != null) {
            condition = CheckConstraintSnapshotGenerator.MYSQL_FINGERPRINT + " = '" + fingerprint + "'";
        }
        return condition == null ? null : CatalogQueries.exists(target, database, condition);
    }

    private static String mssqlDefinition(String end) {
        if (end == null) {
            return null;
        }
        // Liquibase ends statements for SQL Server with a semicolon, which then becomes part of the source
        String text = SqlTokens.withoutFinalSemicolon(end.replace("\r", ""));
        return "(" + mssqlEndsWith(text) + " OR " + mssqlEndsWith(text + ";") + ")";
    }

    private static String mssqlEndsWith(String text) {
        return "HASHBYTES('SHA2_256', RIGHT(REPLACE(OBJECT_DEFINITION(o.object_id), CHAR(13), ''), " + text.length() + ")) = 0x"
                + hash("SHA-256", text, StandardCharsets.UTF_16LE);
    }

    private static String mssqlProperty(String name, boolean value) {
        return " AND OBJECTPROPERTY(o.object_id, '" + name + "') = " + (value ? 1 : 0);
    }

    private static String postgresDefinition(StoredDatabaseLogic<?> logic, String end) {
        if (end == null) {
            return null;
        }
        String compared = ", " + end.codePointCount(0, end.length()) + ")) = '" + md5(end) + "'";
        if (logic instanceof Trigger trigger) {
            String enabledFor = trigger.getAttribute(TriggerSnapshotGenerator.ENABLED_FOR, String.class);
            String state = trigger.isDisabled() ? "D" : enabledFor == null ? "O" : enabledFor.substring(0, 1);
            return "md5(right(pg_get_triggerdef(g.oid, true)" + compared + " AND g.tgenabled = '" + state + "'";
        }
        // the source of an aggregate can't be asked for, and PostgreSQL may do so before it looks at the name
        return "md5(right(rtrim(CASE WHEN p.prokind <> 'a' THEN pg_get_functiondef(p.oid) END, chr(10))" + compared;
    }

    private static String mysqlDefinition(StoredDatabaseLogic<?> logic) {
        if (logic instanceof Trigger trigger) {
            List<SqlTokens.Token> tokens = SqlTokens.of(trigger.getBody(), new MySQLDatabase());
            for (int i = 0; i + 2 < tokens.size(); i++) {
                if (tokens.get(i).isWord("FOR") && tokens.get(i + 1).isWord("EACH") && tokens.get(i + 2).isWord("ROW")) {
                    String action = trigger.getBody().substring(tokens.get(i + 2).end()).trim();
                    String definition = trigger.getAttribute(TriggerSnapshotGenerator.FIRES_ON, String.class) + " " + trigger.getTableName() + " " + action;
                    return "MD5(TRIM(REPLACE(CONCAT(action_timing, ' ', event_manipulation, ' ', event_object_table, ' ', action_statement), CHAR(13), ''))) = '"
                            + md5(definition) + "'";
                }
            }
            return null;
        }
        String fingerprint = logic.getAttribute(RoutineSnapshotGenerator.FINGERPRINT, String.class);
        return fingerprint == null ? null : RoutineSnapshotGenerator.MYSQL_FINGERPRINT + " = '" + fingerprint + "'";
    }

    private static String md5(String text) {
        return hash("MD5", text, StandardCharsets.UTF_8).toLowerCase(Locale.ROOT);
    }

    private static String hash(String algorithm, String text, Charset charset) {
        try {
            return HexFormat.of().withUpperCase().formatHex(MessageDigest.getInstance(algorithm).digest(text.getBytes(charset)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
