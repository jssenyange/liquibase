package liquibase.diff.output.changelog.portable;

import liquibase.Scope;
import liquibase.database.Database;
import liquibase.database.OfflineConnection;
import liquibase.database.core.MSSQLDatabase;
import liquibase.database.core.MySQLDatabase;
import liquibase.database.core.PostgresDatabase;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;

/**
 * The types of database that one changelog can be generated for.
 */
public final class TargetDatabases {

    private static final Map<String, Supplier<Database>> SUPPORTED = Map.of("mssql", MSSQLDatabase::new, "postgresql", PostgresDatabase::new, "mysql", MySQLDatabase::new);
    /** Nothing connects to these databases, but some SQL depends on the version. */
    private static final Map<String, String> VERSIONS = Map.of("mssql", "16.0", "postgresql", "16.0", "mysql", "8.4");

    private TargetDatabases() {
    }

    public static Set<String> supported() {
        return new java.util.TreeSet<>(SUPPORTED.keySet());
    }

    public static boolean supports(Database database) {
        return SUPPORTED.containsKey(database.getShortName());
    }

    /**
     * @param names comma separated names
     */
    public static List<String> parse(String names) {
        return names == null ? List.of() : new ArrayList<>(new LinkedHashSet<>(Arrays.stream(names.split(","))
                .map(name -> name.trim().toLowerCase(Locale.ROOT)).filter(name -> !name.isEmpty()).toList()));
    }

    /**
     * @param connected the databases that take part in the command
     * @return those, and one for each of the names that isn't among them
     */
    public static List<Database> include(List<Database> connected, List<String> names) {
        List<Database> result = new ArrayList<>();
        Set<String> included = new LinkedHashSet<>();
        for (Database database : connected) {
            if (included.add(database.getShortName())) {
                result.add(database);
            }
        }
        for (String name : names) {
            if (included.add(name)) {
                Database database = SUPPORTED.get(name).get();
                database.setConnection(new OfflineConnection("offline:" + name + "?version=" + VERSIONS.get(name), Scope.getCurrentScope().getResourceAccessor()));
                result.add(database);
            }
        }
        return result;
    }
}
