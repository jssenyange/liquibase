package liquibase.diff.output.changelog.portable;

import liquibase.database.Database;
import liquibase.database.core.AbstractPostgresDatabase;
import liquibase.database.core.MSSQLDatabase;
import liquibase.database.core.MySQLDatabase;
import liquibase.datatype.DataTypeFactory;
import liquibase.structure.core.DataType;
import liquibase.structure.core.UserDefinedType;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Finds the column type to use on each target database.
 * <p>
 * Liquibase translates types when a changelog runs, but not always to something that holds the same values. So this works
 * out what the type should be on every database, and looks for one spelling that Liquibase turns into just that everywhere.
 */
public class PortableTypes {

    /** Long enough for most keys, and short enough for the longest key every database allows. */
    static final int KEY_LENGTH = 255;
    private static final Pattern TYPE = Pattern.compile("([^(]+?)\\s*(?:\\((.*?)\\))?\\s*((?:with|without) time zone|unsigned(?: zerofill)?|identity)?\\s*", Pattern.CASE_INSENSITIVE | Pattern.DOTALL);

    private static final Pattern NAMED_TYPE = Pattern.compile("[\\w ]+(?:\\([\\w, ]+\\)[\\w ]*)?");
    private static final Pattern SIZED_TYPE = Pattern.compile("([\\w ]+)(\\(\\d+(?:, ?\\d+)?\\))");
    private static final Pattern MORE_THAN_SIX_DIGITS = Pattern.compile("(?i)^time(?:stamp)?\\w* ?\\((?:[7-9]|\\d\\d)\\)");

    /** What a column can hold, whatever the database calls it. */
    public enum Kind {
        BOOLEAN, TINY, UNSIGNED_TINY, SMALL, UNSIGNED_SMALL, INTEGER, UNSIGNED_INTEGER, BIG, UNSIGNED_BIG, DECIMAL, MONEY, FLOAT, DOUBLE,
        CHAR, VARCHAR, NCHAR, NVARCHAR, TEXT, NTEXT, BINARY, VARBINARY, BLOB, DATE, TIME, DATETIME, ZONED_DATETIME, UUID, JSON, XML,
        /** One of a fixed list of values. */
        ENUM,
        /** Assigned by SQL Server each time the row changes. */
        ROW_VERSION,
        /** Has no equivalent elsewhere, but can be written as text. */
        OTHER
    }

    /**
     * @param size   the length, precision or number of fractional digits, or null
     * @param scale  the digits after the decimal point, or null
     * @param values the allowed values of an enum
     * @param custom the custom data type it comes from, or null
     */
    public record Type(Kind kind, Integer size, Integer scale, List<String> values, UserDefinedType custom) {
        Type(Kind kind, Integer size, Integer scale) {
            this(kind, size, scale, null, null);
        }

        Type withCustom(UserDefinedType type) {
            return new Type(kind, size, scale, values, type);
        }

        boolean isText() {
            return kind == Kind.TEXT || kind == Kind.NTEXT || kind == Kind.OTHER || kind == Kind.JSON || kind == Kind.XML;
        }

        boolean isCharacter() {
            return isText() || kind == Kind.CHAR || kind == Kind.VARCHAR || kind == Kind.NCHAR || kind == Kind.NVARCHAR || kind == Kind.ENUM;
        }
    }

    private final Database source;
    private final Map<String, UserDefinedType> customTypes;

    /**
     * @param customTypes the custom data types by their name in lower case
     */
    public PortableTypes(Database source, Map<String, UserDefinedType> customTypes) {
        this.source = source;
        this.customTypes = customTypes;
    }

    /**
     * @return the type as it is written for the database it comes from
     */
    public String sourceName(DataType type) {
        String name = DataTypeFactory.getInstance().from(type, source).toDatabaseDataType(source).toString();
        return source instanceof MSSQLDatabase ? source.unescapeDataTypeString(name) : name;
    }

    public Type read(DataType type) {
        return read(sourceName(type), 0);
    }

    private Type read(String sql, int depth) {
        String plain = sql.trim();
        if (plain.endsWith("[]")) {
            return new Type(Kind.OTHER, null, null); // an array, also when its elements have a type we know
        }
        String unquoted = plain.replaceAll("[\"`\\[]([^\"`\\]]*)[\"`\\]]", "$1");
        UserDefinedType custom = customTypes.get(unquoted.substring(unquoted.lastIndexOf('.') + 1).toLowerCase(Locale.ROOT));
        if (custom != null && depth < 10) {
            if (custom.getKind() == UserDefinedType.Kind.ENUM) {
                return new Type(Kind.ENUM, null, null, custom.getValues(), custom);
            } else if (custom.getBaseType() != null) {
                Type base = read(custom.getBaseType(), depth + 1);
                return base.custom() == null ? base.withCustom(custom) : base;
            }
            return new Type(Kind.OTHER, null, null, null, custom);
        }
        Matcher matcher = TYPE.matcher(plain);
        if (!matcher.matches()) {
            return new Type(Kind.OTHER, null, null);
        }
        String name = matcher.group(1).trim().toLowerCase(Locale.ROOT).replace("\"", "");
        String parameters = matcher.group(2);
        String suffix = matcher.group(3) == null ? "" : matcher.group(3).toLowerCase(Locale.ROOT);
        if (source instanceof MySQLDatabase && name.equals("enum")) {
            return new Type(Kind.ENUM, null, null, readValues(parameters), null);
        } else if (source instanceof MySQLDatabase && name.equals("set")) {
            // any combination of the values, separated by commas
            return new Type(Kind.NVARCHAR, parameters.length(), null);
        }
        Integer size = number(parameters, 0);
        Integer scale = number(parameters, 1);
        boolean max = parameters != null && parameters.trim().equalsIgnoreCase("max");
        boolean unsigned = suffix.startsWith("unsigned");
        if (source instanceof MSSQLDatabase) {
            return readMssql(name, size, scale, max);
        } else if (source instanceof MySQLDatabase) {
            return readMysql(name, size, scale, unsigned);
        }
        return readPostgres(name + (suffix.isEmpty() ? "" : " " + suffix), size, scale);
    }

    private static List<String> readValues(String parameters) {
        List<String> values = new ArrayList<>();
        Matcher value = Pattern.compile("'((?:[^']|'')*)'").matcher(parameters);
        while (value.find()) {
            values.add(value.group(1).replace("''", "'"));
        }
        return values;
    }

    private static Integer number(String parameters, int index) {
        if (parameters == null) {
            return null;
        }
        String[] parts = parameters.split(",");
        return index < parts.length && parts[index].trim().matches("\\d+") ? Integer.valueOf(parts[index].trim()) : null;
    }

    private static Type readMssql(String name, Integer size, Integer scale, boolean max) {
        return switch (name) {
            case "bit" -> new Type(Kind.BOOLEAN, null, null);
            case "tinyint" -> new Type(Kind.UNSIGNED_TINY, null, null);
            case "smallint" -> new Type(Kind.SMALL, null, null);
            case "int" -> new Type(Kind.INTEGER, null, null);
            case "bigint" -> new Type(Kind.BIG, null, null);
            case "decimal", "numeric" -> new Type(Kind.DECIMAL, size == null ? 18 : size, scale == null ? 0 : scale);
            case "money" -> new Type(Kind.MONEY, 19, 4);
            case "smallmoney" -> new Type(Kind.MONEY, 10, 4);
            case "float" -> new Type(size != null && size < 25 ? Kind.FLOAT : Kind.DOUBLE, null, null);
            case "real" -> new Type(Kind.FLOAT, null, null);
            case "char" -> new Type(Kind.CHAR, size == null ? 1 : size, null);
            case "nchar" -> new Type(Kind.NCHAR, size == null ? 1 : size, null);
            case "varchar" -> max ? new Type(Kind.TEXT, null, null) : new Type(Kind.VARCHAR, size == null ? 1 : size, null);
            case "nvarchar" -> max ? new Type(Kind.NTEXT, null, null) : new Type(Kind.NVARCHAR, size == null ? 1 : size, null);
            case "sysname" -> new Type(Kind.NVARCHAR, 128, null);
            case "text" -> new Type(Kind.TEXT, null, null);
            case "ntext" -> new Type(Kind.NTEXT, null, null);
            case "binary" -> new Type(Kind.BINARY, size == null ? 1 : size, null);
            case "varbinary" -> max ? new Type(Kind.BLOB, null, null) : new Type(Kind.VARBINARY, size == null ? 1 : size, null);
            case "image" -> new Type(Kind.BLOB, null, null);
            case "date" -> new Type(Kind.DATE, null, null);
            case "time" -> new Type(Kind.TIME, size == null ? 7 : size, null);
            case "datetime" -> new Type(Kind.DATETIME, 3, null);
            case "smalldatetime" -> new Type(Kind.DATETIME, 0, null);
            case "datetime2" -> new Type(Kind.DATETIME, size == null ? 7 : size, null);
            case "datetimeoffset" -> new Type(Kind.ZONED_DATETIME, size == null ? 7 : size, null);
            case "uniqueidentifier" -> new Type(Kind.UUID, null, null);
            case "xml" -> new Type(Kind.XML, null, null);
            case "rowversion", "timestamp" -> new Type(Kind.ROW_VERSION, null, null);
            default -> new Type(Kind.OTHER, null, null);
        };
    }

    private static Type readMysql(String name, Integer size, Integer scale, boolean unsigned) {
        return switch (name) {
            case "bit" -> size == null || size == 1 ? new Type(Kind.BOOLEAN, null, null) : new Type(Kind.UNSIGNED_BIG, null, null);
            case "boolean", "bool" -> new Type(Kind.BOOLEAN, null, null);
            case "tinyint" -> size != null && size == 1 && !unsigned ? new Type(Kind.BOOLEAN, null, null)
                    : new Type(unsigned ? Kind.UNSIGNED_TINY : Kind.TINY, null, null);
            case "smallint" -> new Type(unsigned ? Kind.UNSIGNED_SMALL : Kind.SMALL, null, null);
            case "mediumint" -> new Type(Kind.INTEGER, null, null);
            case "int", "integer" -> new Type(unsigned ? Kind.UNSIGNED_INTEGER : Kind.INTEGER, null, null);
            case "bigint" -> new Type(unsigned ? Kind.UNSIGNED_BIG : Kind.BIG, null, null);
            case "decimal", "numeric" -> new Type(Kind.DECIMAL, size == null ? 10 : size, scale == null ? 0 : scale);
            case "float" -> new Type(size != null && size > 24 ? Kind.DOUBLE : Kind.FLOAT, null, null);
            case "double", "double precision", "real" -> new Type(Kind.DOUBLE, null, null);
            case "char" -> new Type(Kind.NCHAR, size == null ? 1 : size, null);
            case "varchar" -> new Type(Kind.NVARCHAR, size, null);
            case "tinytext", "text", "mediumtext", "longtext" -> new Type(Kind.NTEXT, null, null);
            case "binary" -> new Type(Kind.BINARY, size == null ? 1 : size, null);
            case "varbinary" -> new Type(Kind.VARBINARY, size, null);
            case "tinyblob", "blob", "mediumblob", "longblob" -> new Type(Kind.BLOB, null, null);
            case "date" -> new Type(Kind.DATE, null, null);
            case "time" -> new Type(Kind.TIME, size == null ? 0 : size, null);
            case "datetime", "timestamp" -> new Type(Kind.DATETIME, size == null ? 0 : size, null);
            case "year" -> new Type(Kind.SMALL, null, null);
            case "json" -> new Type(Kind.JSON, null, null);
            default -> new Type(Kind.OTHER, null, null);
        };
    }

    private static Type readPostgres(String name, Integer size, Integer scale) {
        return switch (name) {
            case "boolean", "bool" -> new Type(Kind.BOOLEAN, null, null);
            case "bit" -> size == null || size == 1 ? new Type(Kind.CHAR, 1, null) : new Type(Kind.CHAR, size, null);
            case "varbit", "bit varying" -> size == null ? new Type(Kind.TEXT, null, null) : new Type(Kind.VARCHAR, size, null);
            case "smallint", "int2", "smallserial", "serial2" -> new Type(Kind.SMALL, null, null);
            case "integer", "int", "int4", "serial", "serial4" -> new Type(Kind.INTEGER, null, null);
            case "bigint", "int8", "bigserial", "serial8", "oid" -> new Type(Kind.BIG, null, null);
            case "numeric", "decimal" -> new Type(Kind.DECIMAL, size, size == null ? null : scale == null ? 0 : scale);
            case "money" -> new Type(Kind.MONEY, 19, 4);
            case "real", "float4" -> new Type(Kind.FLOAT, null, null);
            case "double precision", "float8", "float" -> new Type(Kind.DOUBLE, null, null);
            case "char", "character", "bpchar" -> new Type(Kind.NCHAR, size == null ? 1 : size, null);
            case "varchar", "character varying" -> size == null ? new Type(Kind.NTEXT, null, null) : new Type(Kind.NVARCHAR, size, null);
            case "text", "citext", "name" -> new Type(Kind.NTEXT, null, null);
            case "bytea" -> new Type(Kind.BLOB, null, null);
            case "date" -> new Type(Kind.DATE, null, null);
            case "time", "time without time zone" -> new Type(Kind.TIME, size == null ? 6 : size, null);
            case "timestamp", "timestamp without time zone" -> new Type(Kind.DATETIME, size == null ? 6 : size, null);
            case "timestamptz", "timestamp with time zone" -> new Type(Kind.ZONED_DATETIME, size == null ? 6 : size, null);
            case "uuid" -> new Type(Kind.UUID, null, null);
            case "json", "jsonb" -> new Type(Kind.JSON, null, null);
            case "xml" -> new Type(Kind.XML, null, null);
            default -> new Type(Kind.OTHER, null, null);
        };
    }

    /**
     * @param inKey whether the column is part of a key or index, which can't hold text of any length
     * @return the type to use on a database other than the source, best first. The others hold the same values as well.
     */
    private static List<String> choices(Type type, Database target, boolean inKey) {
        if (target instanceof MSSQLDatabase) {
            return mssql(type, inKey);
        } else if (target instanceof MySQLDatabase) {
            return mysql(type, inKey);
        }
        return postgres(type);
    }

    private static List<String> mssql(Type type, boolean inKey) {
        Integer size = type.size();
        return switch (type.kind()) {
            case BOOLEAN -> List.of("bit");
            case UNSIGNED_TINY -> List.of("tinyint");
            case TINY, SMALL -> List.of("smallint");
            case UNSIGNED_SMALL, INTEGER -> List.of("int");
            case UNSIGNED_INTEGER, BIG -> List.of("bigint");
            case UNSIGNED_BIG -> List.of("decimal(20, 0)");
            case DECIMAL -> decimal(type, 38, 10);
            case MONEY -> List.of(size == 19 ? "money" : "smallmoney");
            case FLOAT -> List.of("real");
            case DOUBLE -> List.of("float(53)");
            case CHAR -> List.of(size > 8000 ? "varchar(max)" : "char(" + size + ")");
            case VARCHAR -> List.of(size > 8000 ? "varchar(max)" : "varchar(" + size + ")");
            case NCHAR -> List.of(size > 4000 ? "nvarchar(max)" : "nchar(" + size + ")");
            case NVARCHAR -> List.of(size > 4000 ? "nvarchar(max)" : "nvarchar(" + size + ")");
            case TEXT, NTEXT, OTHER, JSON -> List.of(inKey ? "nvarchar(" + KEY_LENGTH + ")" : "nvarchar(max)");
            case XML -> List.of("xml");
            case BINARY -> List.of(size > 8000 ? "varbinary(max)" : "binary(" + size + ")");
            case VARBINARY -> List.of(size > 8000 ? "varbinary(max)" : "varbinary(" + size + ")");
            case BLOB -> List.of(inKey ? "varbinary(" + KEY_LENGTH + ")" : "varbinary(max)");
            case ROW_VERSION -> List.of("rowversion");
            case DATE -> List.of("date");
            case TIME -> List.of("time(" + size + ")", "time");
            case DATETIME -> size > 3 ? List.of("datetime2(" + size + ")", "datetime2") : List.of("datetime2(" + size + ")", "datetime2", "datetime");
            case ZONED_DATETIME -> List.of("datetimeoffset(" + size + ")");
            case UUID -> List.of("uniqueidentifier");
            case ENUM -> List.of("nvarchar(" + longest(type.values()) + ")");
        };
    }

    private static List<String> postgres(Type type) {
        Integer size = type.size();
        return switch (type.kind()) {
            case BOOLEAN -> List.of("boolean");
            case UNSIGNED_TINY, TINY, SMALL -> List.of("smallint");
            case UNSIGNED_SMALL, INTEGER -> List.of("integer");
            case UNSIGNED_INTEGER, BIG -> List.of("bigint");
            case UNSIGNED_BIG -> List.of("numeric(20, 0)", "decimal(20, 0)");
            case DECIMAL -> size == null ? List.of("numeric", "decimal") : decimal(type, 1000, 0);
            case MONEY -> List.of("numeric(" + size + ", 4)", "decimal(" + size + ", 4)", "numeric", "decimal");
            case FLOAT -> List.of("real", "float(24)");
            case DOUBLE -> List.of("double precision", "float(53)", "float");
            case CHAR, NCHAR -> List.of("char(" + size + ")", "nchar(" + size + ")");
            case VARCHAR, NVARCHAR -> List.of("varchar(" + size + ")");
            case TEXT, NTEXT, OTHER -> List.of("text");
            case JSON -> List.of("jsonb");
            case XML -> List.of("xml");
            case BINARY, VARBINARY, BLOB, ROW_VERSION -> List.of("bytea");
            case DATE -> List.of("date");
            case TIME -> withDigits("time", size, " without time zone");
            case DATETIME -> withDigits("timestamp", size, " without time zone");
            case ZONED_DATETIME -> withDigits("timestamp", size, " with time zone");
            case UUID -> List.of("uuid");
            case ENUM -> List.of("varchar(" + longest(type.values()) + ")");
        };
    }

    /** More digits than the column needs are fine. PostgreSQL keeps six when none are given, and reduces seven to six. */
    private static List<String> withDigits(String name, int digits, String suffix) {
        List<String> result = new ArrayList<>();
        if (digits < 6) {
            result.add(name + "(" + digits + ")" + suffix);
        }
        result.add(name + suffix);
        result.add(name + "(6)" + suffix);
        return result;
    }

    /** Leaves out nchar and nvarchar, whose character set can't hold every character and differs from that of other columns. */
    private static List<String> mysql(Type type, boolean inKey) {
        Integer size = type.size();
        return switch (type.kind()) {
            case BOOLEAN -> List.of("bit(1)");
            case UNSIGNED_TINY -> List.of("tinyint unsigned");
            case TINY -> List.of("tinyint");
            case SMALL -> List.of("smallint");
            case UNSIGNED_SMALL -> List.of("smallint unsigned");
            case INTEGER -> List.of("int");
            case UNSIGNED_INTEGER -> List.of("int unsigned");
            case BIG -> List.of("bigint");
            case UNSIGNED_BIG -> List.of("bigint unsigned");
            case DECIMAL -> decimal(type, 65, 30);
            case MONEY -> List.of("decimal(" + size + ", 4)");
            case FLOAT -> List.of("float", "real");
            case DOUBLE -> List.of("double", "double precision", "float(53)");
            case CHAR, NCHAR -> List.of(size > 255 ? "varchar(" + size + ")" : "char(" + size + ")");
            // a row can't be longer than 65535 bytes
            case VARCHAR, NVARCHAR -> size > 16000 ? List.of("longtext") : List.of("varchar(" + size + ")");
            case TEXT, NTEXT, OTHER -> List.of(inKey ? "varchar(" + KEY_LENGTH + ")" : "longtext");
            case XML -> List.of("longtext");
            case JSON -> List.of("json");
            case BINARY -> List.of(size > 255 ? "varbinary(" + size + ")" : "binary(" + size + ")");
            case VARBINARY -> List.of(size > 65000 ? "longblob" : "varbinary(" + size + ")");
            case BLOB -> List.of(inKey ? "varbinary(" + KEY_LENGTH + ")" : "longblob");
            case ROW_VERSION -> List.of("binary(8)");
            case DATE -> List.of("date");
            case TIME -> List.of(Math.min(size, 6) == 0 ? "time" : "time(" + Math.min(size, 6) + ")");
            case DATETIME -> List.of(Math.min(size, 6) == 0 ? "datetime" : "datetime(" + Math.min(size, 6) + ")");
            case ZONED_DATETIME -> List.of(Math.min(size, 6) == 0 ? "timestamp" : "timestamp(" + Math.min(size, 6) + ")");
            case UUID -> List.of("char(36)");
            case ENUM -> List.of("enum(" + String.join(", ", type.values().stream().map(value -> CatalogQueries.literal(value.replace("\\", "\\\\"))).toList()) + ")");
        };
    }

    private static List<String> decimal(Type type, int maxSize, int defaultScale) {
        int size = type.size() == null ? maxSize : Math.min(type.size(), maxSize);
        int scale = Math.min(type.scale() == null ? defaultScale : type.scale(), size);
        String parameters = "(" + size + ", " + scale + ")";
        return List.of("decimal" + parameters, "numeric" + parameters);
    }

    private static int longest(List<String> values) {
        return Math.max(1, values.stream().mapToInt(String::length).max().orElse(1));
    }

    /**
     * @return the type to write in a changeset that is only for this database
     */
    public String forDatabase(DataType column, Database target, boolean inKey) {
        if (isSource(target)) {
            return sourceName(column);
        }
        return choices(read(column), target, inKey).get(0);
    }

    /**
     * @return a type that is right on all of the databases, or null if there is none
     */
    public String forAll(DataType column, List<Database> databases, boolean inKey) {
        Type type = read(column);
        List<Set<String>> allowed = new ArrayList<>();
        Set<String> candidates = new LinkedHashSet<>();
        candidates.add(sourceName(column));
        for (Database database : databases) {
            Set<String> results = new LinkedHashSet<>();
            if (isSource(database)) {
                results.add(written(sourceName(column), database));
            } else {
                for (String choice : choices(type, database, inKey)) {
                    results.add(written(choice, database));
                }
                candidates.addAll(choices(type, database, inKey));
            }
            allowed.add(results);
        }
        candidates.addAll(commonNames(type));
        for (String candidate : candidates) {
            boolean fits = true;
            for (int i = 0; fits && i < databases.size(); i++) {
                fits = allowed.get(i).contains(written(candidate, databases.get(i)));
            }
            if (fits) {
                return candidate;
            }
        }
        return null;
    }

    /**
     * Uses a property for the name of the type. The length stays with the column if all databases have the same.
     *
     * @return the type, or null if it is too special for that
     */
    public String asProperty(DataType column, List<Database> databases, boolean inKey, ChangelogProperties properties) {
        Type type = read(column);
        String name = sourceName(column);
        if (databases.size() == 1 || type.custom() != null || type.values() != null || !NAMED_TYPE.matcher(name).matches()) {
            return null;
        }
        Map<Database, String> versions = new LinkedHashMap<>();
        databases.forEach(database -> versions.put(database, forDatabase(column, database, inKey).toLowerCase(Locale.ROOT)));
        List<Matcher> sized = versions.values().stream().map(SIZED_TYPE::matcher).filter(Matcher::matches).toList();
        if (sized.size() == databases.size() && sized.stream().map(version -> version.group(2).replace(" ", "")).distinct().count() == 1) {
            versions.replaceAll((database, version) -> version.substring(0, version.indexOf('(')).trim());
            Matcher source = SIZED_TYPE.matcher(name);
            return source.matches() ? properties.define(source.group(1), versions) + source.group(2) : null;
        }
        boolean limited = inKey && databases.stream().anyMatch(database -> !forDatabase(column, database, false).equalsIgnoreCase(versions.get(database)));
        return properties.define(name + (limited ? "_key" : ""), versions);
    }

    /**
     * @return whether a column on the target has a type that this one is converted to
     */
    boolean isConvertedTo(DataType column, DataType actual, Database target, boolean inKey) {
        PortableTypes targetTypes = new PortableTypes(target, Map.of());
        Type found = targetTypes.read(actual);
        return choices(read(column), target, inKey).stream().map(choice -> targetTypes.read(choice, 0)).anyMatch(found::equals);
    }

    private static List<String> commonNames(Type type) {
        Integer size = type.size();
        return switch (type.kind()) {
            case BOOLEAN -> List.of("boolean");
            case DATETIME -> List.of("datetime(" + size + ")", "datetime2(" + size + ")", "timestamp(" + size + ")");
            case NVARCHAR -> List.of("nvarchar(" + size + ")");
            case TEXT -> List.of("longtext", "clob");
            case NTEXT, OTHER -> List.of("ntext", "nclob");
            case BLOB -> List.of("longblob", "blob");
            case FLOAT -> List.of("real");
            case DOUBLE -> List.of("double");
            case UUID -> List.of("uuid");
            default -> List.of();
        };
    }

    boolean isSource(Database database) {
        return database.getShortName().equals(source.getShortName());
    }

    /**
     * @return what Liquibase makes of a type when the changelog runs on a database
     */
    static String written(String type, Database database) {
        if (isPostgres(database) && MORE_THAN_SIX_DIGITS.matcher(type).find()) {
            return "not supported"; // fails when the changelog runs
        }
        return DataTypeFactory.getInstance().fromDescription(type, database).toDatabaseDataType(database).toSql()
                .toLowerCase(Locale.ROOT).replaceAll("\\s+", " ").replaceAll(" ?([(),]) ?", "$1");
    }

    /**
     * @return whether two columns of this type can hold the values, but not what the type stands for
     */
    static boolean becomesText(Type type) {
        return type.kind() == Kind.OTHER;
    }

    static boolean isPostgres(Database database) {
        return database instanceof AbstractPostgresDatabase;
    }
}
