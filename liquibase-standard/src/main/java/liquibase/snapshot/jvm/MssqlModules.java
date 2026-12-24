package liquibase.snapshot.jvm;

import liquibase.database.Database;
import liquibase.exception.DatabaseException;

import java.util.List;
import java.util.Map;

/**
 * Reads the source of SQL Server objects that are written in SQL.
 */
final class MssqlModules {

    /** Present, and false, on objects created with QUOTED_IDENTIFIER OFF. */
    static final String QUOTED_IDENTIFIER = "quotedIdentifier";
    /** Present, and false, on objects created with ANSI_NULLS OFF. */
    static final String ANSI_NULLS = "ansiNulls";

    private MssqlModules() {
    }

    static List<Map<String, ?>> read(Database database, String schemaName, String types) throws DatabaseException {
        return SchemaLogicSnapshotGenerator.query(database, "SELECT o.name AS NAME, m.definition AS DEFINITION, m.uses_quoted_identifier AS QUOTED, "
                + "m.uses_ansi_nulls AS NULLS, OBJECT_NAME(o.parent_object_id) AS TABLE_NAME, t.is_disabled AS IS_DISABLED, "
                + "CASE WHEN o.type IN ('PC', 'FS', 'FT', 'AF', 'TA') THEN 1 ELSE 0 END AS IS_CLR "
                + "FROM sys.objects o LEFT JOIN sys.sql_modules m ON m.object_id = o.object_id LEFT JOIN sys.triggers t ON t.object_id = o.object_id "
                + "WHERE SCHEMA_NAME(o.schema_id) = ? AND o.is_ms_shipped = 0 AND o.type IN (" + types + ") "
                + "AND NOT EXISTS (SELECT 1 FROM sys.extended_properties e WHERE e.class = 1 AND e.major_id = o.object_id AND e.name = 'microsoft_database_tools_support') "
                + "ORDER BY o.name", schemaName);
    }

    /**
     * @return the definition, or null after warning that there is none
     */
    static String definition(Map<String, ?> row, String kind, SchemaLogicSnapshotGenerator<?> generator) {
        String definition = SchemaLogicSnapshotGenerator.text(row, "DEFINITION");
        if (definition == null) {
            generator.warn("Not captured: " + kind + " " + SchemaLogicSnapshotGenerator.text(row, "NAME")
                    + (SchemaLogicSnapshotGenerator.flag(row, "IS_CLR") ? " is a CLR object" : " is encrypted, or you have no permission to read its source"));
            return null;
        }
        return SchemaLogicSnapshotGenerator.normalizeLineEndings(definition);
    }

    static void copySettings(Map<String, ?> row, liquibase.structure.DatabaseObject object) {
        if (!SchemaLogicSnapshotGenerator.flag(row, "QUOTED")) {
            object.setAttribute(QUOTED_IDENTIFIER, Boolean.FALSE);
        }
        if (!SchemaLogicSnapshotGenerator.flag(row, "NULLS")) {
            object.setAttribute(ANSI_NULLS, Boolean.FALSE);
        }
    }
}
