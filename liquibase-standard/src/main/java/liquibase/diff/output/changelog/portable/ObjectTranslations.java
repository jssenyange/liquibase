package liquibase.diff.output.changelog.portable;

import liquibase.Scope;
import liquibase.change.Change;
import liquibase.change.core.RawSQLChange;
import liquibase.changelog.ChangeSet;
import liquibase.database.Database;
import liquibase.database.core.MySQLDatabase;
import liquibase.diff.output.changelog.portable.DatabaseObjectTranslator.Definition;
import liquibase.diff.output.changelog.portable.DatabaseObjectTranslator.Request;
import liquibase.diff.output.changelog.portable.DatabaseObjectTranslator.Translation;
import liquibase.diff.output.changelog.portable.DatabaseObjectTranslator.TranslationException;
import liquibase.exception.CommandValidationException;
import liquibase.structure.core.Trigger;

import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Fills in placeholders with SQL drafted by a {@link DatabaseObjectTranslator}, for the kinds of object it was asked for.
 */
public class ObjectTranslations {

    /** Label of changesets that nobody has looked at yet. */
    public static final String NEEDS_REVIEW = "needs-review";

    private static final String TRANSLATED = "Translated from ";

    private static final Map<String, ObjectKind> KINDS = new LinkedHashMap<>();

    static {
        KINDS.put("triggers", ObjectKind.TRIGGER);
        KINDS.put("types", ObjectKind.TYPE);
        KINDS.put("views", ObjectKind.VIEW);
        KINDS.put("procedures", ObjectKind.PROCEDURE);
        KINDS.put("functions", ObjectKind.FUNCTION);
        KINDS.put("checks", ObjectKind.CHECK_CONSTRAINT);
    }

    /**
     * Knows the changesets that don't have to be written again.
     */
    public interface WrittenBefore {
        /**
         * @return the SQL of a changeset that is kept, or null if there is none
         */
        String findSql(String id, String sourceHash);
    }

    /**
     * @param comment what to tell whoever reviews it
     */
    record Draft(List<Change> changes, String comment) {
    }

    private final DatabaseObjectTranslator translator;
    private final String model;
    private final Set<ObjectKind> kinds;
    private final Database source;
    private final TargetDatabasePlanner planner;
    private final WrittenBefore before;
    /** What objects look like on each target, by name. */
    private final Map<String, Map<String, String>> written = new HashMap<>();
    private final Set<String> drafted = new LinkedHashSet<>();
    private boolean announced;
    private String givenUp;

    public ObjectTranslations(ChangelogOutputOptions options, Database source, TargetDatabasePlanner planner, WrittenBefore before) {
        this.translator = find();
        this.model = options.getTranslationModel();
        this.kinds = options.getTranslatedKinds();
        this.source = source;
        this.planner = planner;
        this.before = before;
    }

    private static DatabaseObjectTranslator find() {
        List<DatabaseObjectTranslator> translators = Scope.getCurrentScope().getServiceLocator().findInstances(DatabaseObjectTranslator.class);
        return translators.isEmpty() ? null : translators.get(0);
    }

    /**
     * @return whether there is a translator on the class path
     */
    public static boolean isAvailable() {
        return find() != null;
    }

    /**
     * @return whether a changeset was drafted by a translator, reviewed or not
     */
    static boolean isTranslation(ChangeSet changeSet) {
        return changeSet.getComments() != null && changeSet.getComments().contains(" - " + TRANSLATED);
    }

    /**
     * @param names comma separated, such as "triggers,views", or "all"
     */
    public static Set<ObjectKind> parseKinds(String names) throws CommandValidationException {
        Set<ObjectKind> result = EnumSet.noneOf(ObjectKind.class);
        for (String name : names == null ? new String[0] : names.toLowerCase(Locale.ROOT).trim().split("\\s*,\\s*")) {
            if (name.equals("all")) {
                result.addAll(KINDS.values());
            } else if (KINDS.containsKey(name)) {
                result.add(KINDS.get(name));
            } else if (!name.isEmpty()) {
                throw new CommandValidationException("Invalid value for --translate-objects: " + name + ". Supported are all, " + String.join(", ", KINDS.keySet()));
            }
        }
        return result;
    }

    /**
     * @return what {@link #parseKinds} reads, or null for none
     */
    public static String formatKinds(Set<ObjectKind> kinds) {
        return kinds.isEmpty() ? null : KINDS.entrySet().stream().filter(entry -> kinds.contains(entry.getValue())).map(Map.Entry::getKey).collect(Collectors.joining(","));
    }

    /**
     * @param placeholder a version of an object that can't be converted
     * @param id          the id of its changeset
     * @return what to write instead, or null to leave the placeholder
     */
    Draft translate(TargetDatabasePlanner.Variant placeholder, String id) {
        ChangeTarget original = placeholder.idTarget();
        ChangeTarget target = placeholder.target(); // can have another name there
        Database database = placeholder.databases().get(0);
        String name = target.getName() == null ? target.getRelationName() : target.getName();
        String sql = planner.sourceSql(original);
        if (sql == null || target.getAction() == ChangeTarget.Action.DROP) {
            return null;
        }
        String earlier = before.findSql(id, placeholder.sourceHash());
        if (earlier != null) {
            remember(target.getKind(), name, database, earlier);
            planner.isWritten(original, database);
            return null;
        }
        boolean noEquivalent = target.getKind() == ObjectKind.TYPE && database instanceof MySQLDatabase;
        if (!kinds.contains(target.getKind()) || noEquivalent || translator == null || givenUp != null) {
            return null;
        }
        if (original.getObject() instanceof Trigger trigger && trigger.isDisabled()) {
            tell("Left for you to write, " + target.describe() + " for " + database.getShortName() + ": it is disabled on " + source.getShortName() + ", and a translation would run");
            return null;
        }
        Request request = new Request(target.getKind().name().toLowerCase(Locale.ROOT).replace('_', ' '), name, name.equals(target.getTableName()) ? null : target.getTableName(),
                target.getAction() == ChangeTarget.Action.REPLACE, sql, source.getShortName(), database.getShortName(), findUsed(original, database));
        announce();
        tell("Translating " + target.describe() + " for " + database.getShortName());
        try {
            Translation translation = translator.translate(request, model);
            List<String> statements = translation.statements().stream().map(String::trim).toList();
            String problem = statements.isEmpty() ? "there is no equivalent: " + String.join(" ", translation.notes())
                    : TranslationCheck.findProblem(target, statements, database, planner.knownNames());
            if (problem != null) {
                tell("Left for you to write, " + target.describe() + " for " + database.getShortName() + ": " + problem);
                return null;
            }
            remember(target.getKind(), name, database, String.join("\n", statements));
            drafted.add(id);
            planner.isWritten(original, database);
            String notes = translation.notes().isEmpty() ? "" : " Differences: " + String.join(" ", translation.notes());
            return new Draft(statements.stream().map(ObjectTranslations::sqlChange).toList(),
                    TRANSLATED + source.getShortName() + " by " + translation.model() + ", review it before deploying." + notes);
        } catch (TranslationException e) {
            tell("Left for you to write, " + target.describe() + " for " + database.getShortName() + ": " + e.getMessage());
            if (e.isPermanent()) {
                givenUp = e.getMessage();
                tell("WARNING: Nothing else is translated, because every request would fail in the same way.");
            }
            return null;
        }
    }

    private void remember(ObjectKind kind, String name, Database database, String sql) {
        written.computeIfAbsent(database.getShortName(), key -> new HashMap<>()).put(name.toLowerCase(Locale.ROOT), sql);
        if (kind == ObjectKind.VIEW) {
            planner.addView(database, name);
        }
    }

    private List<Definition> findUsed(ChangeTarget target, Database database) {
        Map<String, String> known = written.getOrDefault(database.getShortName(), Collections.emptyMap());
        List<Definition> result = new ArrayList<>();
        for (Definition definition : planner.definitionsFor(target, database)) {
            String better = known.get(definition.name().toLowerCase(Locale.ROOT));
            result.add(better == null ? definition : new Definition(definition.kind(), definition.name(), definition.source(), better));
        }
        return result;
    }

    private void announce() {
        if (!announced) {
            announced = true;
            tell("Translating with " + translator.getName() + " (" + model + "). It gets the source of each object, and the definitions of the tables, views, data types and routines "
                    + "that the object uses. It doesn't get any rows, connection details or credentials of the database.");
        }
    }

    /**
     * @return what the user has to do with the result, or null if nothing was translated
     */
    public String getSummary() {
        return drafted.isEmpty() ? null : "Drafted by " + translator.getName() + " and labelled " + NEEDS_REVIEW + ": " + drafted.stream().collect(Collectors.joining(", "))
                + ". Review these before deploying, because an update runs them whether they have been reviewed or not.";
    }

    private static void tell(String message) {
        Scope.getCurrentScope().getUI().sendMessage(message);
    }

    private static Change sqlChange(String sql) {
        RawSQLChange change = new RawSQLChange(sql);
        change.setSplitStatements(false);
        change.setStripComments(false);
        return change;
    }
}
