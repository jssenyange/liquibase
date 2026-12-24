package liquibase.diff.output.changelog.portable;

import liquibase.Scope;
import liquibase.changelog.ChangeLogParameters;
import liquibase.changelog.ChangeLogProperty;
import liquibase.changelog.ChangeSet;
import liquibase.changelog.DatabaseChangeLog;
import liquibase.database.Database;
import liquibase.exception.LiquibaseException;
import liquibase.exception.UnexpectedLiquibaseException;
import liquibase.parser.ChangeLogParserFactory;
import liquibase.resource.Resource;
import liquibase.resource.ResourceAccessor;
import liquibase.util.StreamUtil;

import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.function.UnaryOperator;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Changelog properties for what every database has a name of its own for, such as a data type. With these one changeset
 * is right for all of them.
 */
public class ChangelogProperties {

    private static final Pattern REFERENCE = Pattern.compile("\\$\\{([\\w.]+)}");

    /** What each property is on each database. */
    private final Map<String, Map<Database, String>> values = new TreeMap<>();
    /** Finds the value of a property in the file that changesets are added to. */
    private final Map<Database, UnaryOperator<String>> existing = new HashMap<>();

    /**
     * @param changelog the file that changesets are added to
     * @param databases the databases it is for
     */
    public void readExisting(Resource changelog, List<Database> databases) {
        String path = changelog.getPath();
        try {
            if (StreamUtil.readStreamAsString(changelog.openInputStream()).isBlank()) {
                return;
            }
            for (Database database : databases) {
                ResourceAccessor accessor = new ExistingChangeSets.ChangelogAccessor(changelog, Scope.getCurrentScope().getResourceAccessor());
                ChangeLogParameters parameters = new ChangeLogParameters(database);
                DatabaseChangeLog parsed = ChangeLogParserFactory.getInstance().getParser(path, accessor).parse(path, parameters, accessor);
                existing.put(database, name -> parameters.getValue(name, parsed) == null ? null : parameters.getValue(name, parsed).toString());
            }
        } catch (LiquibaseException | IOException e) {
            throw new UnexpectedLiquibaseException("Cannot read " + path + " to see which properties it already has: " + e.getMessage()
                    + ". Fix it, or write to a new file.", e);
        }
    }

    /**
     * @param name   what to call the property, unless that means something else already
     * @param wanted its value on each database
     * @return how to refer to it
     */
    String define(String name, Map<Database, String> wanted) {
        String plain = name.toLowerCase(Locale.ROOT).replaceAll("\\W+", "_").replaceAll("^_|_$", "");
        String unique = plain;
        for (int i = 2; !isFree(unique, wanted); i++) {
            unique = plain + "_" + i;
        }
        values.put(unique, new LinkedHashMap<>(wanted));
        return "${" + unique + "}";
    }

    private boolean isFree(String name, Map<Database, String> wanted) {
        return (!values.containsKey(name) || values.get(name).equals(wanted)) && wanted.entrySet().stream().allMatch(entry -> {
            String there = existing.getOrDefault(entry.getKey(), any -> null).apply(name);
            return there == null || there.equals(entry.getValue());
        });
    }

    /**
     * @param kept properties of the previous file, for changesets that were taken over from it
     * @return the definitions that these changesets need and that the file doesn't have
     */
    public List<ChangeLogProperty> neededBy(List<ChangeSet> changeSets, List<ChangeLogProperty> kept) {
        Set<String> used = new TreeSet<>();
        if (!values.isEmpty() || !kept.isEmpty()) {
            for (ChangeSet changeSet : changeSets) {
                Matcher reference = REFERENCE.matcher(StableIdGenerator.contentOf(changeSet.getChanges()));
                while (reference.find()) {
                    used.add(reference.group(1));
                }
            }
        }
        List<ChangeLogProperty> result = new ArrayList<>();
        for (String name : used) {
            if (!values.containsKey(name)) {
                kept.stream().filter(property -> name.equalsIgnoreCase(property.getName())).forEach(result::add);
                continue;
            }
            Map<String, List<String>> databases = new LinkedHashMap<>();
            values.get(name).forEach((database, value) -> {
                if (existing.getOrDefault(database, any -> null).apply(name) == null) {
                    databases.computeIfAbsent(value, any -> new ArrayList<>()).add(database.getShortName());
                }
            });
            databases.forEach((value, names) -> result.add(property(name, value, String.join(",", names))));
        }
        return result;
    }

    static ChangeLogProperty property(String name, String value, String dbms) {
        ChangeLogProperty property = new ChangeLogProperty();
        property.setName(name);
        property.setValue(value);
        property.setDbms(dbms);
        return property;
    }
}
