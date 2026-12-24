package liquibase.diff.output.changelog.portable;

import liquibase.database.Database;
import liquibase.structure.core.Function;
import liquibase.structure.core.StoredDatabaseLogic;
import liquibase.structure.core.Trigger;
import liquibase.util.SqlTokens;

import java.util.*;

import static liquibase.diff.output.changelog.portable.TenantTable.lower;

/**
 * What happens to other tables when rows are added, read from the source of the triggers.
 */
class TriggerEffects {

    private static final Set<String> REFUSING = Set.of("raiserror", "throw", "raise", "signal");

    private final Database database;
    private final Map<String, String> routines = new HashMap<>();
    /** For each table, the ones that decide whether a row is accepted. */
    private final Map<String, Set<String>> readBy = new HashMap<>();
    /** For each table, the ones whose triggers add rows to it. */
    private final Map<String, Set<String>> writtenBy = new HashMap<>();

    /**
     * @param logic  the triggers, and the routines that they can use
     * @param tables the names of all tables, in lower case
     */
    TriggerEffects(Collection<? extends StoredDatabaseLogic<?>> logic, Set<String> tables, Database database) {
        this.database = database;
        for (StoredDatabaseLogic<?> object : logic) {
            if (!(object instanceof Trigger) && object.getBody() != null) {
                // the name of an overloaded function has its argument types as well
                String name = object instanceof Function function ? function.getFunctionName() : object.getName();
                routines.merge(lower(name), object.getBody(), (one, other) -> one + "\n" + other);
            }
        }
        for (StoredDatabaseLogic<?> object : logic) {
            if (object instanceof Trigger trigger && trigger.getBody() != null && !trigger.isDisabled() && trigger.getTableName() != null && firesOnInsert(trigger.getBody())) {
                add(lower(trigger.getTableName()), trigger.getBody(), tables);
            }
        }
    }

    private void add(String table, String body, Set<String> tables) {
        Set<String> mentioned = new TreeSet<>();
        Set<String> written = new TreeSet<>();
        boolean refuses = false;
        Set<String> seen = new HashSet<>();
        Deque<String> sources = new ArrayDeque<>(List.of(body));
        while (!sources.isEmpty()) {
            List<SqlTokens.Token> tokens = SqlTokens.of(sources.pop(), database);
            for (int i = 0; i < tokens.size(); i++) {
                SqlTokens.Token token = tokens.get(i);
                if (!token.isName()) {
                    continue;
                }
                String name = nameOf(token);
                refuses |= REFUSING.contains(name);
                if (routines.containsKey(name) && seen.add(name)) {
                    sources.push(routines.get(name));
                }
                if (tables.contains(name) && !name.equals(table)) {
                    mentioned.add(name);
                }
                if (token.isWord("INSERT") || token.isWord("MERGE")) {
                    String target = nameAfter(tokens, i + 1);
                    if (tables.contains(target) && !target.equals(table)) {
                        written.add(target);
                    }
                }
            }
        }
        written.forEach(other -> writtenBy.computeIfAbsent(other, name -> new TreeSet<>()).add(table));
        if (refuses) {
            mentioned.removeAll(written);
            readBy.computeIfAbsent(table, name -> new TreeSet<>()).addAll(mentioned);
        }
    }

    /**
     * @return the last part of the name that starts here, after an optional INTO
     */
    private static String nameAfter(List<SqlTokens.Token> tokens, int position) {
        int i = position < tokens.size() && tokens.get(position).isWord("INTO") ? position + 1 : position;
        while (i + 2 < tokens.size() && tokens.get(i + 1).isSymbol('.')) {
            i += 2;
        }
        return i < tokens.size() ? nameOf(tokens.get(i)) : "";
    }

    private static String nameOf(SqlTokens.Token token) {
        return lower(token.text()).replaceAll("^[\\[\"`]|[]\"`]$", "");
    }

    private boolean firesOnInsert(String body) {
        List<SqlTokens.Token> tokens = SqlTokens.of(body, database);
        for (int i = 1; i < tokens.size(); i++) {
            SqlTokens.Token token = tokens.get(i);
            boolean executeAs = token.isWord("AS") && (tokens.get(i - 1).isWord("EXECUTE") || tokens.get(i - 1).isWord("EXEC"));
            if (token.isWord("INSERT")) {
                return true;
            }
            if ((token.isWord("AS") && !executeAs) || token.isWord("BEGIN") || token.isWord("EACH")) {
                return false;
            }
        }
        return false;
    }

    /**
     * @return the tables to fill before this one
     */
    Set<String> neededFirst(String table) {
        Set<String> result = new TreeSet<>(readBy.getOrDefault(table, Set.of()));
        result.addAll(writtenBy.getOrDefault(table, Set.of()));
        return result;
    }

    boolean isFilledByTrigger(String table) {
        return writtenBy.containsKey(table);
    }
}
