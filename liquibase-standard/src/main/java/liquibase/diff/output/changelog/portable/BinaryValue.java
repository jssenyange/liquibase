package liquibase.diff.output.changelog.portable;

import liquibase.database.Database;
import liquibase.database.core.AbstractPostgresDatabase;
import liquibase.database.core.MySQLDatabase;
import liquibase.statement.DatabaseFunction;

import java.util.HexFormat;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Binary data as part of an insert, which every database writes in its own way.
 */
public final class BinaryValue {

    private static final Pattern WRITTEN = Pattern.compile("0x([0-9a-f]*)|x'()'|decode\\('([0-9a-f]*)', 'hex'\\)");

    private BinaryValue() {
    }

    /**
     * @return the value in SQL, or null if there is no way to write it for this database
     */
    public static DatabaseFunction of(byte[] value, Database database) {
        return TargetDatabases.supports(database) ? of(HexFormat.of().formatHex(value), database) : null;
    }

    private static DatabaseFunction of(String hex, Database database) {
        if (database instanceof AbstractPostgresDatabase) {
            return new DatabaseFunction("decode('" + hex + "', 'hex')");
        }
        return new DatabaseFunction(hex.isEmpty() && database instanceof MySQLDatabase ? "x''" : "0x" + hex);
    }

    static boolean isBinary(Object value) {
        return value instanceof DatabaseFunction function && function.getValue() != null && WRITTEN.matcher(function.getValue()).matches();
    }

    /**
     * @param value a value for which {@link #isBinary} is true
     */
    static DatabaseFunction convert(DatabaseFunction value, Database database) {
        return of(hex(value), database);
    }

    static String hex(DatabaseFunction value) {
        Matcher written = WRITTEN.matcher(value.getValue());
        if (!written.matches()) {
            throw new IllegalArgumentException(value.getValue());
        }
        return written.group(1) != null ? written.group(1) : written.group(3) != null ? written.group(3) : "";
    }
}
