package liquibase.diff.output.changelog.core;

import liquibase.exception.UnexpectedLiquibaseException;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;
import org.yaml.snakeyaml.error.YAMLException;

import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * Adds changesets to the end of a YAML or JSON changelog, leaving what is there as it is.
 */
final class ChangelogAppender {

    private static final String ROOT = "databaseChangeLog";
    private static final Pattern YAML_FIRST_ITEM = Pattern.compile("(?m)^" + ROOT + ":[ \\t]*(?:#.*)?\\R(?:[ \\t]*(?:#.*)?\\R)*([ \\t]*)-[ \\t\\r\\n]");
    private static final Pattern JSON_END = Pattern.compile("][\\s]*}\\s*$");

    private ChangelogAppender() {
    }

    /**
     * @param existing the current changelog
     * @param added    a complete changelog with only the new changesets
     */
    static String appendYaml(String existing, String added) {
        int count = count(added);
        if (count == 0 || existing.isBlank()) {
            return count == 0 ? existing : added;
        }
        Matcher first = YAML_FIRST_ITEM.matcher(existing);
        Matcher firstAdded = YAML_FIRST_ITEM.matcher(added);
        if (!first.find() || !firstAdded.find()) {
            throw cannotAppend(null);
        }
        String oldIndent = firstAdded.group(1);
        String items = added.substring(firstAdded.start(1)).lines()
                .map(line -> line.isBlank() || !line.startsWith(oldIndent) ? line : first.group(1) + line.substring(oldIndent.length()))
                .collect(Collectors.joining("\n"));
        return verified(existing.stripTrailing() + "\n" + items.stripTrailing() + "\n", existing, count);
    }

    static String appendJson(String existing, String added) {
        int count = count(added);
        if (count == 0 || existing.isBlank()) {
            return count == 0 ? existing : added;
        }
        Matcher end = JSON_END.matcher(existing);
        if (!end.find()) {
            throw cannotAppend(null);
        }
        String before = existing.substring(0, end.start()).stripTrailing();
        String items = added.substring(added.indexOf('[') + 1, added.lastIndexOf(']')).strip();
        return verified(before + (before.endsWith("[") ? "\n  " : ",\n  ") + items + "\n" + existing.substring(end.start()), existing, count);
    }

    /**
     * Files are written in many ways, so this makes sure that nothing was lost.
     */
    private static String verified(String result, String existing, int added) {
        int expected = count(existing) + added;
        int actual;
        try {
            actual = count(result);
        } catch (YAMLException e) {
            throw cannotAppend(e);
        }
        if (actual != expected) {
            throw cannotAppend(null);
        }
        return result;
    }

    private static int count(String changelog) {
        Object root = new Yaml(new SafeConstructor(new LoaderOptions())).load(changelog);
        Object entries = root instanceof Map<?, ?> map ? map.get(ROOT) : null;
        return entries instanceof List<?> list ? list.size() : 0;
    }

    private static UnexpectedLiquibaseException cannotAppend(Exception cause) {
        return new UnexpectedLiquibaseException("Cannot add changesets to this file, because of how it is laid out. Write them to a new file and include that.", cause);
    }
}
