package liquibase.diff.output.changelog.portable;

import liquibase.database.Database;
import liquibase.database.core.MSSQLDatabase;
import liquibase.database.core.MySQLDatabase;
import liquibase.statement.DatabaseFunction;

import java.math.BigDecimal;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Converts the functions that are commonly used as the default value of a column.
 */
final class PortableDefaults {

    private static final Pattern NOW = Pattern.compile("(?:getdate|sysdatetime|sysdatetimeoffset|now|transaction_timestamp|statement_timestamp|clock_timestamp)\\(\\d?\\)"
            + "|(?:current_timestamp|localtimestamp|current_datetime)(?:\\(\\d?\\))?");
    private static final Pattern UTC_NOW = Pattern.compile("getutcdate\\(\\)|sysutcdatetime\\(\\)|utc_timestamp\\(\\d?\\)"
            + "|timezone\\('utc', ?(?:now\\(\\)|current_timestamp)\\)|\\(?(?:now\\(\\)|current_timestamp)\\)? at time zone 'utc'");
    private static final Pattern TODAY = Pattern.compile("current_date(?:\\(\\))?|curdate\\(\\)|\\(?now\\(\\)\\)?::date|convert\\(\\[?date\\]?, ?getdate\\(\\)(?:, ?0)?\\)|cast\\(getdate\\(\\) as date\\)");
    private static final Pattern NEW_ID = Pattern.compile("newid\\(\\)|newsequentialid\\(\\)|gen_random_uuid\\(\\)|uuid_generate_v4\\(\\)|uuid\\(\\)");

    private static final Pattern QUOTED = Pattern.compile("(?is)(?:N|B|_\\w+)?'(.*)'");

    private PortableDefaults() {
    }

    /**
     * @param sql  the expression in the source database
     * @param type the type of the column
     * @return the expression for the target, or null if it isn't one of the known functions
     */
    static String convert(String sql, PortableTypes.Type type, Database target) {
        String function = withoutParentheses(sql.trim().toLowerCase(Locale.ROOT));
        if (NEW_ID.matcher(function).matches()) {
            return target instanceof MSSQLDatabase ? "newid()" : target instanceof MySQLDatabase ? "(uuid())" : "gen_random_uuid()";
        }
        boolean today = TODAY.matcher(function).matches();
        boolean utc = UTC_NOW.matcher(function).matches();
        if (!today && !utc && !NOW.matcher(function).matches()) {
            return null;
        }
        int digits = type.size() == null ? 0 : Math.min(type.size(), 6);
        String precision = digits == 0 ? "" : "(" + digits + ")";
        if (type.kind() == PortableTypes.Kind.DATE) {
            return target instanceof MSSQLDatabase ? (utc ? "getutcdate()" : "getdate()")
                    : target instanceof MySQLDatabase ? (utc ? "(utc_date())" : "(curdate())") : utc ? "(now() AT TIME ZONE 'utc')::date" : "CURRENT_DATE";
        } else if (type.kind() == PortableTypes.Kind.TIME && !today) {
            return target instanceof MSSQLDatabase ? (utc ? "sysutcdatetime()" : "sysdatetime()")
                    : target instanceof MySQLDatabase ? (utc ? "(utc_time" : "(curtime") + (digits == 0 ? "()" : precision) + ")"
                    : utc ? "(now() AT TIME ZONE 'utc')::time" : "LOCALTIME";
        } else if (type.kind() != PortableTypes.Kind.DATETIME && type.kind() != PortableTypes.Kind.ZONED_DATETIME) {
            return null;
        } else if (today) {
            return target instanceof MSSQLDatabase ? "CONVERT(date, getdate())" : target instanceof MySQLDatabase ? "(curdate())" : "CURRENT_DATE";
        } else if (utc && type.kind() == PortableTypes.Kind.DATETIME) {
            return target instanceof MSSQLDatabase ? "sysutcdatetime()"
                    : target instanceof MySQLDatabase ? "(utc_timestamp" + (digits == 0 ? "()" : precision) + ")" : "(now() AT TIME ZONE 'utc')";
        } else if (type.kind() == PortableTypes.Kind.ZONED_DATETIME && target instanceof MSSQLDatabase) {
            return "sysdatetimeoffset()";
        }
        // Liquibase writes this as the function that each database has for it
        return "current_timestamp" + precision;
    }

    /**
     * @param sql  one of the known functions
     * @param type the name of the column's type, as the result depends on it
     */
    static String nameOf(String sql, String type) {
        String function = withoutParentheses(sql.trim().toLowerCase(Locale.ROOT));
        String name = function.matches("\\w+(?:\\(\\d?\\))?") ? function.replaceFirst("\\(.*", "") : TODAY.matcher(function).matches() ? "today" : "utc_now";
        return NEW_ID.matcher(function).matches() ? name : name + "_" + type;
    }

    /**
     * @return whether Liquibase itself writes this function in the way the database needs it
     */
    static boolean isWrittenAs(String portable, String original, Database source) {
        if (!portable.startsWith("current_timestamp")) {
            return portable.equalsIgnoreCase(original);
        }
        String function = withoutParentheses(original.trim().toLowerCase(Locale.ROOT));
        if (source instanceof MySQLDatabase) {
            Matcher digits = Pattern.compile("\\((\\d)\\)").matcher(function);
            Matcher wanted = Pattern.compile("\\((\\d)\\)").matcher(portable);
            return (function.startsWith("current_timestamp") || function.startsWith("now(")) && (digits.find() ? digits.group(1) : "").equals(wanted.find() ? wanted.group(1) : "");
        }
        return source instanceof MSSQLDatabase ? function.equals("getdate()") || function.equals("current_timestamp")
                : function.equals("now()") || function.equals("current_timestamp");
    }

    /**
     * @return the same text for the same default value, whatever the database
     */
    static String normalize(Object value, PortableTypes.Type type, Database target) {
        String text = value instanceof DatabaseFunction function ? String.valueOf(function.getValue()) : String.valueOf(value);
        String known = value instanceof DatabaseFunction || value instanceof String ? convert(text, type, target) : null;
        if (known != null) {
            return known;
        }
        String plain = withoutParentheses(text.trim()).replaceFirst("(?i)::[a-z ]+(?:\\(\\d+\\))?$", "").replace("\\'", "'");
        Matcher literal = QUOTED.matcher(plain);
        if (literal.matches()) {
            plain = literal.group(1).replace("''", "'");
        }
        if (type.kind() == PortableTypes.Kind.BOOLEAN) {
            return plain.equals("1") || plain.equalsIgnoreCase("true") ? "true" : "false";
        }
        try {
            return new BigDecimal(plain).stripTrailingZeros().toPlainString();
        } catch (NumberFormatException e) {
            return plain;
        }
    }

    private static String withoutParentheses(String sql) {
        String result = sql;
        while (result.startsWith("(") && result.endsWith(")") && closes(result)) {
            result = result.substring(1, result.length() - 1).trim();
        }
        return result;
    }

    /** Whether the first parenthesis is closed by the last one. */
    private static boolean closes(String sql) {
        int depth = 0;
        for (int i = 0; i < sql.length(); i++) {
            depth += sql.charAt(i) == '(' ? 1 : sql.charAt(i) == ')' ? -1 : 0;
            if (depth == 0) {
                return i == sql.length() - 1;
            }
        }
        return false;
    }
}
