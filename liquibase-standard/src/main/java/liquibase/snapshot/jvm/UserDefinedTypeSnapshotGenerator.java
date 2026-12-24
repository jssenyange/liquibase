package liquibase.snapshot.jvm;

import liquibase.database.Database;
import liquibase.database.core.AbstractPostgresDatabase;
import liquibase.database.core.MSSQLDatabase;
import liquibase.exception.DatabaseException;
import liquibase.structure.core.Schema;
import liquibase.structure.core.UserDefinedType;

import java.util.*;
import java.util.stream.Collectors;

/**
 * Reads custom data types. MySQL has none: its ENUM and SET are part of the column.
 */
public class UserDefinedTypeSnapshotGenerator extends SchemaLogicSnapshotGenerator<UserDefinedType> {

    private static final String INDENT = ",\n    ";

    public UserDefinedTypeSnapshotGenerator() {
        super(UserDefinedType.class);
    }

    @Override
    protected boolean supportsPostgres(AbstractPostgresDatabase database) {
        return database.supportsEnumTypeSnapshot() || database.supportsCompositeTypeSnapshot();
    }

    @Override
    protected List<UserDefinedType> read(Schema schema, Database database) throws DatabaseException {
        String schemaName = schemaName(schema, database);
        List<UserDefinedType> types = new ArrayList<>();
        if (database instanceof MSSQLDatabase) {
            readAliases(types, database, schemaName);
            readTableTypes(types, database, schemaName);
            warnNotCaptured("CLR types", query(database, "SELECT name AS NAME FROM sys.types WHERE is_user_defined = 1 AND is_assembly_type = 1 "
                    + "AND SCHEMA_NAME(schema_id) = ? ORDER BY name", schemaName));
        } else if (database instanceof AbstractPostgresDatabase postgres) {
            if (postgres.supportsEnumTypeSnapshot()) {
                readEnums(types, database, schemaName);
            }
            if (postgres.supportsCompositeTypeSnapshot()) {
                readDomains(types, database, schemaName);
                readComposites(types, database, schemaName);
                warnNotCaptured("range types", query(database, "SELECT t.typname AS name FROM pg_type t JOIN pg_namespace n ON n.oid = t.typnamespace "
                        + "WHERE n.nspname = ? AND t.typtype = 'r' " + RoutineSnapshotGenerator.notInternal("pg_type", "t.oid") + " ORDER BY 1", schemaName));
            }
        }
        types.forEach(type -> type.setSchema(schema));
        return types;
    }

    private static UserDefinedType type(Map<String, ?> row, UserDefinedType.Kind kind) {
        return new UserDefinedType().setName(text(row, "NAME")).setKind(kind);
    }

    private void readEnums(List<UserDefinedType> types, Database database, String schemaName) throws DatabaseException {
        Map<String, List<String>> values = new LinkedHashMap<>();
        for (Map<String, ?> row : query(database, "SELECT t.typname AS name, e.enumlabel AS label FROM pg_type t JOIN pg_namespace n ON n.oid = t.typnamespace "
                + "LEFT JOIN pg_enum e ON e.enumtypid = t.oid WHERE n.nspname = ? AND t.typtype = 'e' "
                + RoutineSnapshotGenerator.notInternal("pg_type", "t.oid") + " ORDER BY 1, e.enumsortorder", schemaName)) {
            List<String> labels = values.computeIfAbsent(text(row, "NAME"), name -> new ArrayList<>());
            if (row.get("LABEL") != null) {
                labels.add(text(row, "LABEL"));
            }
        }
        values.forEach((name, labels) -> types.add(new UserDefinedType().setName(name).setKind(UserDefinedType.Kind.ENUM).setValues(labels)
                .setBody("AS ENUM (" + labels.stream().map(label -> "'" + label.replace("'", "''") + "'").collect(Collectors.joining(", ")) + ")")));
    }

    private void readDomains(List<UserDefinedType> types, Database database, String schemaName) throws DatabaseException {
        Map<String, List<String>> checks = new HashMap<>();
        Map<String, List<String>> conditions = new HashMap<>();
        for (Map<String, ?> row : query(database, "SELECT t.typname AS name, 'CONSTRAINT ' || quote_ident(c.conname) || ' ' AS prefix, pg_get_constraintdef(c.oid, true) AS definition "
                + "FROM pg_constraint c JOIN pg_type t ON t.oid = c.contypid JOIN pg_namespace n ON n.oid = t.typnamespace WHERE n.nspname = ? AND c.contype = 'c' "
                + "ORDER BY 1, c.conname", schemaName)) {
            checks.computeIfAbsent(text(row, "NAME"), name -> new ArrayList<>()).add(text(row, "PREFIX") + text(row, "DEFINITION"));
            conditions.computeIfAbsent(text(row, "NAME"), name -> new ArrayList<>()).add(text(row, "DEFINITION"));
        }
        for (Map<String, ?> row : query(database, "SELECT t.typname AS name, format_type(t.typbasetype, t.typtypmod) AS base_type, t.typnotnull AS not_null, "
                + "t.typdefault AS default_value, (SELECT quote_ident(cn.nspname) || '.' || quote_ident(c.collname) FROM pg_collation c JOIN pg_namespace cn ON cn.oid = c.collnamespace "
                + "WHERE c.oid = t.typcollation AND t.typcollation <> b.typcollation) AS collation_name "
                + "FROM pg_type t JOIN pg_type b ON b.oid = t.typbasetype JOIN pg_namespace n ON n.oid = t.typnamespace WHERE n.nspname = ? AND t.typtype = 'd' "
                + RoutineSnapshotGenerator.notInternal("pg_type", "t.oid") + " ORDER BY 1", schemaName)) {
            StringBuilder body = new StringBuilder("AS ").append(text(row, "BASE_TYPE"));
            if (row.get("COLLATION_NAME") != null) {
                body.append(" COLLATE ").append(text(row, "COLLATION_NAME"));
            }
            if (row.get("DEFAULT_VALUE") != null) {
                body.append(" DEFAULT ").append(text(row, "DEFAULT_VALUE"));
            }
            if (flag(row, "NOT_NULL")) {
                body.append(" NOT NULL");
            }
            checks.getOrDefault(text(row, "NAME"), List.of()).forEach(check -> body.append(" ").append(check));
            UserDefinedType domain = type(row, UserDefinedType.Kind.DOMAIN).setBaseType(text(row, "BASE_TYPE")).setBody(normalizeLineEndings(body.toString()));
            domain.setAttribute("default", text(row, "DEFAULT_VALUE"));
            domain.setAttribute("checks", conditions.get(text(row, "NAME")));
            types.add(domain);
        }
    }

    private void readComposites(List<UserDefinedType> types, Database database, String schemaName) throws DatabaseException {
        Map<String, List<String>> fields = new LinkedHashMap<>();
        for (Map<String, ?> row : query(database, "SELECT t.relname AS name, quote_ident(a.attname) || ' ' || format_type(a.atttypid, a.atttypmod) AS field "
                + "FROM pg_class t JOIN pg_namespace n ON n.oid = t.relnamespace LEFT JOIN pg_attribute a ON a.attrelid = t.oid AND a.attnum > 0 AND NOT a.attisdropped "
                + "WHERE n.nspname = ? AND t.relkind = 'c' " + RoutineSnapshotGenerator.notFromExtension("t.oid") + " ORDER BY 1, a.attnum", schemaName)) {
            List<String> all = fields.computeIfAbsent(text(row, "NAME"), name -> new ArrayList<>());
            if (row.get("FIELD") != null) {
                all.add(text(row, "FIELD"));
            }
        }
        fields.forEach((name, all) -> types.add(new UserDefinedType().setName(name).setKind(UserDefinedType.Kind.COMPOSITE)
                .setBody("AS (" + String.join(", ", all) + ")")));
    }

    private void readAliases(List<UserDefinedType> types, Database database, String schemaName) throws DatabaseException {
        for (Map<String, ?> row : query(database, "SELECT t.name AS NAME, b.name AS BASE_NAME, t.max_length AS MAX_LENGTH, t.precision AS PRECISION_, t.scale AS SCALE_, "
                + "t.is_nullable AS IS_NULLABLE FROM sys.types t JOIN sys.types b ON b.user_type_id = t.system_type_id "
                + "WHERE t.is_user_defined = 1 AND t.is_table_type = 0 AND t.is_assembly_type = 0 AND SCHEMA_NAME(t.schema_id) = ? ORDER BY t.name", schemaName)) {
            String base = mssqlType(row);
            types.add(type(row, UserDefinedType.Kind.ALIAS).setBaseType(base).setBody("FROM " + base + (flag(row, "IS_NULLABLE") ? " NULL" : " NOT NULL")));
        }
    }

    private void readTableTypes(List<UserDefinedType> types, Database database, String schemaName) throws DatabaseException {
        for (Map<String, ?> row : query(database, "SELECT name AS NAME, type_table_object_id AS ID, is_memory_optimized AS IN_MEMORY FROM sys.table_types "
                + "WHERE is_user_defined = 1 AND SCHEMA_NAME(schema_id) = ? ORDER BY name", schemaName)) {
            if (flag(row, "IN_MEMORY")) {
                warnNotCaptured("memory-optimized table types", List.of(row));
                continue;
            }
            int id = number(row, "ID");
            List<String> parts = new ArrayList<>();
            for (Map<String, ?> column : query(database, "SELECT c.name AS NAME, ty.name AS BASE_NAME, SCHEMA_NAME(ty.schema_id) AS TYPE_SCHEMA, ty.is_user_defined AS IS_CUSTOM, "
                    + "c.max_length AS MAX_LENGTH, c.precision AS PRECISION_, c.scale AS SCALE_, c.is_nullable AS IS_NULLABLE, dc.definition AS DEFAULT_VALUE, "
                    + "cc.definition AS COMPUTED, cc.is_persisted AS IS_PERSISTED, CAST(ic.seed_value AS NVARCHAR(50)) AS SEED, CAST(ic.increment_value AS NVARCHAR(50)) AS STEP, "
                    + "CASE WHEN c.collation_name <> CAST(DATABASEPROPERTYEX(DB_NAME(), 'Collation') AS NVARCHAR(128)) THEN c.collation_name END AS COLLATION_NAME "
                    + "FROM sys.columns c JOIN sys.types ty ON ty.user_type_id = c.user_type_id LEFT JOIN sys.default_constraints dc ON dc.object_id = c.default_object_id "
                    + "LEFT JOIN sys.computed_columns cc ON cc.object_id = c.object_id AND cc.column_id = c.column_id "
                    + "LEFT JOIN sys.identity_columns ic ON ic.object_id = c.object_id AND ic.column_id = c.column_id WHERE c.object_id = ? ORDER BY c.column_id", id)) {
                parts.add(mssqlColumn(column));
            }
            parts.addAll(mssqlKeys(database, id));
            for (Map<String, ?> check : query(database, "SELECT definition AS DEFINITION FROM sys.check_constraints WHERE parent_object_id = ? ORDER BY definition", id)) {
                parts.add("CHECK " + text(check, "DEFINITION"));
            }
            types.add(type(row, UserDefinedType.Kind.TABLE).setBody(normalizeLineEndings("AS TABLE (\n    " + String.join(INDENT, parts) + "\n)")));
        }
    }

    private static String mssqlColumn(Map<String, ?> column) {
        StringBuilder definition = new StringBuilder(mssqlName(text(column, "NAME"))).append(" ");
        if (column.get("COMPUTED") != null) {
            return definition.append("AS ").append(text(column, "COMPUTED")).append(flag(column, "IS_PERSISTED") ? " PERSISTED" : "").toString();
        }
        definition.append(flag(column, "IS_CUSTOM")
                ? mssqlName(text(column, "TYPE_SCHEMA")) + "." + mssqlName(text(column, "BASE_NAME")) : mssqlType(column));
        if (column.get("COLLATION_NAME") != null) {
            definition.append(" COLLATE ").append(text(column, "COLLATION_NAME"));
        }
        if (column.get("SEED") != null) {
            definition.append(" IDENTITY(").append(text(column, "SEED")).append(", ").append(text(column, "STEP")).append(")");
        }
        definition.append(flag(column, "IS_NULLABLE") ? " NULL" : " NOT NULL");
        if (column.get("DEFAULT_VALUE") != null) {
            definition.append(" DEFAULT ").append(text(column, "DEFAULT_VALUE"));
        }
        return definition.toString();
    }

    private static List<String> mssqlKeys(Database database, int tableId) throws DatabaseException {
        Map<Integer, StringJoiner> keys = new LinkedHashMap<>();
        for (Map<String, ?> row : query(database, "SELECT i.index_id AS ID, i.name AS NAME, i.type_desc AS KIND, i.is_primary_key AS IS_PRIMARY, "
                + "i.is_unique_constraint AS IS_UNIQUE_CONSTRAINT, c.name AS COLUMN_NAME, x.is_descending_key AS IS_DESCENDING "
                + "FROM sys.indexes i JOIN sys.index_columns x ON x.object_id = i.object_id AND x.index_id = i.index_id AND x.is_included_column = 0 "
                + "JOIN sys.columns c ON c.object_id = x.object_id AND c.column_id = x.column_id WHERE i.object_id = ? ORDER BY i.index_id, x.key_ordinal", tableId)) {
            String prefix;
            if (flag(row, "IS_PRIMARY")) {
                prefix = "PRIMARY KEY " + text(row, "KIND");
            } else if (flag(row, "IS_UNIQUE_CONSTRAINT")) {
                prefix = "UNIQUE " + text(row, "KIND");
            } else {
                prefix = "INDEX " + mssqlName(text(row, "NAME")) + " " + text(row, "KIND");
            }
            keys.computeIfAbsent(number(row, "ID"), id -> new StringJoiner(", ", prefix + " (", ")"))
                    .add(mssqlName(text(row, "COLUMN_NAME")) + (flag(row, "IS_DESCENDING") ? " DESC" : ""));
        }
        return keys.values().stream().map(StringJoiner::toString).toList();
    }

    private static String mssqlName(String name) {
        return "[" + name.replace("]", "]]") + "]";
    }

    /**
     * @param row has BASE_NAME, MAX_LENGTH in bytes, PRECISION_ and SCALE_
     */
    private static String mssqlType(Map<String, ?> row) {
        String name = text(row, "BASE_NAME");
        int length = number(row, "MAX_LENGTH");
        return switch (name) {
            case "varchar", "char", "varbinary", "binary" -> name + "(" + (length < 0 ? "max" : length) + ")";
            case "nvarchar", "nchar" -> name + "(" + (length < 0 ? "max" : length / 2) + ")";
            case "decimal", "numeric" -> name + "(" + number(row, "PRECISION_") + ", " + number(row, "SCALE_") + ")";
            case "datetime2", "datetimeoffset", "time" -> name + "(" + number(row, "SCALE_") + ")";
            default -> name;
        };
    }
}
