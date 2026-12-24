package liquibase.diff.output.changelog.portable;

import liquibase.Scope;
import liquibase.change.AddColumnConfig;
import liquibase.change.Change;
import liquibase.change.ChangeFactory;
import liquibase.change.ColumnConfig;
import liquibase.change.ConstraintsConfig;
import liquibase.change.core.*;
import liquibase.database.Database;
import liquibase.database.core.MSSQLDatabase;
import liquibase.database.core.MySQLDatabase;
import liquibase.exception.DatabaseException;
import liquibase.exception.UnexpectedLiquibaseException;
import liquibase.parser.core.ParsedNodeException;
import liquibase.snapshot.DatabaseSnapshot;
import liquibase.snapshot.jvm.ComputedColumns;
import liquibase.statement.DatabaseFunction;
import liquibase.statement.SequenceNextValueFunction;
import liquibase.structure.DatabaseObject;
import liquibase.structure.core.*;
import liquibase.util.SqlTokens;

import java.util.*;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * Decides, for a changelog that has to run on several types of database, which changes they can share, which ones each
 * database needs its own version of, and which ones somebody has to write by hand.
 */
public class TargetDatabasePlanner {

    /** Set on a change that replaces a view in a way PostgreSQL can't do without dropping it first. */
    public static final String COLUMNS_CHANGED_ATTRIBUTE = "changelogViewColumnsChanged";

    private static final Set<ObjectKind> SCHEMA_LOGIC = EnumSet.of(ObjectKind.TRIGGER, ObjectKind.FUNCTION, ObjectKind.PROCEDURE, ObjectKind.TYPE,
            ObjectKind.TYPE_VALUE, ObjectKind.CHECK_CONSTRAINT);

    private static final String WRITTEN_BY_HAND = "Written by hand for ";
    /** What every database allows. */
    private static final int MAX_NAME_LENGTH = 63;

    /**
     * One version of a change.
     *
     * @param idTarget    what the changeset id is made from
     * @param target      what the changeset does, with the names used on these databases
     * @param databases   the databases it is for
     * @param onlyVersion whether the other databases have no version of their own
     * @param sourceHash  for something that has to be written by hand, identifies what it was written from
     */
    public record Variant(ChangeTarget idTarget, ChangeTarget target, List<Database> databases, List<Change> changes, boolean onlyVersion, String sourceHash) {
        public boolean isPlaceholder() {
            return changes.stream().anyMatch(StopChange.class::isInstance);
        }
    }

    /**
     * What becomes of a change on one database: other changes, nothing, or a message for whoever has to write it.
     */
    private record Converted(ChangeTarget target, List<Change> changes, String todo) {
        static Converted to(ChangeTarget target, List<Change> changes) {
            return new Converted(target, changes, null);
        }

        static Converted nothing() {
            return new Converted(null, List.of(), null);
        }

        static Converted todo(ChangeTarget target, String message) {
            return new Converted(target, List.of(), message);
        }
    }

    /** Thrown when databases need different versions of a change. */
    private static class NotSharedException extends RuntimeException {
        NotSharedException() {
            super(null, null, false, false);
        }
    }

    private final Database source;
    private final List<Database> databases;
    private final PortableTypes types;
    private final ChangelogProperties properties;
    private final Map<String, Relation> relations = new HashMap<>();
    private final Map<String, UserDefinedType> customTypes = new HashMap<>();
    private final Set<String> keyColumns = new HashSet<>();
    private final Set<String> singleKeyColumns = new HashSet<>();
    /** Names that are used on more than one table, which not every database allows. */
    private final Set<String> repeatedIndexNames;
    private final Set<String> repeatedForeignKeyNames;
    private final Set<String> repeatedCheckNames;
    private final Set<String> checkNames = new HashSet<>();
    private final Set<String> routineNames = new HashSet<>();
    private final Set<String> triggerNames = new HashSet<>();
    /** Functions and procedures by name, of which PostgreSQL can have several, ordered by their arguments. */
    private final Map<String, List<StoredDatabaseLogic<?>>> routines = new HashMap<>();
    private final Set<String> repeatedTriggerNames;
    private final Map<Column, Optional<String>> sharedTypes = new IdentityHashMap<>();
    private final Map<Table, Map<String, ComputedColumns.Computed>> computedColumns = new IdentityHashMap<>();
    /** Views that a database doesn't have, because they couldn't be converted. */
    private final Map<Database, Set<String>> missingViews = new HashMap<>();
    private final Set<String> changedEnums = new HashSet<>();
    private final Map<String, Set<String>> summary = new LinkedHashMap<>();
    /** Further changes that converting the current one calls for, by what they are for. */
    private Map<String, Map<Database, Converted>> additions = new LinkedHashMap<>();

    /**
     * @param snapshot  describes the objects that the changes create
     * @param databases the databases the changelog is for
     * @param properties takes the names that differ between the databases
     */
    public TargetDatabasePlanner(DatabaseSnapshot snapshot, Database source, List<Database> databases, ChangelogProperties properties) {
        this.properties = properties;
        this.source = source;
        this.databases = databases;
        for (Class<? extends Relation> type : List.of(Table.class, View.class)) {
            snapshot.get(type).forEach(relation -> relations.put(key(relation.getName()), relation));
        }
        snapshot.get(UserDefinedType.class).forEach(type -> customTypes.put(key(type.getName()), type));
        this.types = new PortableTypes(source, customTypes);

        snapshot.get(PrimaryKey.class).forEach(pk -> {
            addKey(pk.getTable(), pk.getColumns());
            if (pk.getColumns().size() == 1 && pk.getTable() != null) {
                singleKeyColumns.add(key(pk.getTable().getName(), pk.getColumns().get(0).getName()));
            }
        });
        snapshot.get(Index.class).forEach(index -> addKey(index.getRelation(), index.getColumns()));
        snapshot.get(UniqueConstraint.class).forEach(unique -> addKey(unique.getRelation(), unique.getColumns()));
        snapshot.get(ForeignKey.class).forEach(fk -> {
            addKey(fk.getForeignKeyTable(), fk.getForeignKeyColumns());
            addKey(fk.getPrimaryKeyTable(), fk.getPrimaryKeyColumns());
        });

        Stream<String[]> indexNames = Stream.of(
                snapshot.get(PrimaryKey.class).stream().map(pk -> new String[]{pk.getName(), name(pk.getTable())}),
                snapshot.get(Index.class).stream().map(index -> new String[]{index.getName(), name(index.getRelation())}),
                snapshot.get(UniqueConstraint.class).stream().map(unique -> new String[]{unique.getName(), name(unique.getRelation())}),
                relations.values().stream().map(relation -> new String[]{relation.getName(), "\u0000"})).flatMap(Function.identity());
        this.repeatedIndexNames = repeated(indexNames);
        this.repeatedForeignKeyNames = repeated(snapshot.get(ForeignKey.class).stream().map(fk -> new String[]{fk.getName(), name(fk.getForeignKeyTable())}));
        this.repeatedCheckNames = repeated(snapshot.get(CheckConstraint.class).stream().map(check -> new String[]{check.getName(), check.getTableName()}));
        snapshot.get(CheckConstraint.class).forEach(check -> checkNames.add(key(check.getName())));
        snapshot.get(liquibase.structure.core.Function.class).forEach(function -> routineNames.add(key(function.getFunctionName())));
        snapshot.get(StoredProcedure.class).forEach(procedure -> routineNames.add(key(StoredProcedure.getProcedureName(procedure))));
        Stream.<StoredDatabaseLogic<?>>concat(snapshot.get(liquibase.structure.core.Function.class).stream(), snapshot.get(StoredProcedure.class).stream())
                .sorted(Comparator.comparing(TargetDatabasePlanner::arguments)).forEach(routine -> routines.computeIfAbsent(key(routineName(routine)), name -> new ArrayList<>()).add(routine));
        this.repeatedTriggerNames = repeated(snapshot.get(Trigger.class).stream().map(trigger -> new String[]{trigger.getName(), trigger.getTableName()}));
        snapshot.get(Trigger.class).forEach(trigger -> triggerNames.add(key(trigger.getName())));
    }

    private static Set<String> repeated(Stream<String[]> namesAndTables) {
        Map<String, Set<String>> tables = new HashMap<>();
        namesAndTables.filter(pair -> pair[0] != null).forEach(pair -> tables.computeIfAbsent(key(pair[0]), name -> new HashSet<>()).add(key(String.valueOf(pair[1]))));
        return tables.entrySet().stream().filter(entry -> entry.getValue().size() > 1).map(Map.Entry::getKey).collect(Collectors.toSet());
    }

    private void addKey(Relation table, List<Column> columns) {
        if (table != null) {
            columns.forEach(column -> keyColumns.add(key(table.getName(), column.getName())));
        }
    }

    private static String name(DatabaseObject object) {
        return object == null ? null : object.getName();
    }

    private static String key(String... names) {
        return Arrays.stream(names).map(name -> name == null ? "" : name.toLowerCase(Locale.ROOT)).collect(Collectors.joining("\u0000"));
    }

    /**
     * @param changes changes that act on one object
     * @return the versions of them, in the order in which they have to run
     */
    public List<Variant> plan(ChangeTarget target, List<Change> changes) {
        List<ComputedColumn> computed = findComputedColumns(changes);
        if (computed.isEmpty()) {
            return planVersions(target, changes);
        }
        List<Change> others = withoutColumns(changes, computed);
        List<Variant> result = new ArrayList<>(others.isEmpty() ? List.of() : planVersions(target, others));
        for (ComputedColumn column : computed) {
            additions = new LinkedHashMap<>();
            databases.forEach(database -> new Converter(database, false).addComputed(column));
            additions.values().forEach(addition -> result.addAll(variants(addition.values().iterator().next().target(), addition)));
        }
        return result;
    }

    /** @param constraints what else applies to it, or null */
    private record ComputedColumn(String table, Column column, ComputedColumns.Computed computed, ConstraintsConfig constraints) {
    }

    /**
     * Neither createTable nor addColumn can create these on every database, so they are added afterwards.
     */
    private List<ComputedColumn> findComputedColumns(List<Change> changes) {
        if (PortableTypes.isPostgres(source) && databases.stream().allMatch(types::isSource)) {
            return List.of(); // has them as a default value, which works there
        }
        List<ComputedColumn> result = new ArrayList<>();
        for (Change change : changes) {
            String name = change instanceof CreateTableChange create ? create.getTableName() : change instanceof AddColumnChange add ? add.getTableName() : null;
            if (name == null || !(relations.get(key(name)) instanceof Table table)) {
                continue;
            }
            Map<String, ComputedColumns.Computed> computed = computedColumns.computeIfAbsent(table, this::readComputedColumns);
            List<? extends ColumnConfig> columns = change instanceof CreateTableChange create ? create.getColumns() : ((AddColumnChange) change).getColumns();
            for (ColumnConfig config : columns) {
                if (computed.containsKey(config.getName())) {
                    if (config.getConstraints() != null && Boolean.TRUE.equals(config.getConstraints().isPrimaryKey())) {
                        note("Created as an ordinary column, because it is in the primary key", name + "." + config.getName() + " (computed)");
                    } else {
                        result.add(new ComputedColumn(name, findColumn(name, config.getName()), computed.get(config.getName()), config.getConstraints()));
                    }
                }
            }
        }
        return result;
    }

    private Map<String, ComputedColumns.Computed> readComputedColumns(Table table) {
        try {
            return ComputedColumns.read(table, source);
        } catch (DatabaseException e) {
            throw new UnexpectedLiquibaseException("Cannot read the computed columns of table " + table.getName(), e);
        }
    }

    private static List<Change> withoutColumns(List<Change> changes, List<ComputedColumn> computed) {
        Set<String> names = computed.stream().map(column -> column.column().getName()).collect(Collectors.toSet());
        List<Change> result = new ArrayList<>();
        for (Change original : changes) {
            Change change = original instanceof CreateTableChange || original instanceof AddColumnChange ? copy(original) : original;
            if (change instanceof CreateTableChange create) {
                create.getColumns().removeIf(column -> names.contains(column.getName()));
            } else if (change instanceof AddColumnChange add) {
                add.getColumns().removeIf(column -> names.contains(column.getName()));
                add.set(ChangeTarget.ATTRIBUTE, null);
                if (add.getColumns().isEmpty()) {
                    continue;
                }
            }
            result.add(change);
        }
        return result;
    }

    private List<Variant> planVersions(ChangeTarget target, List<Change> changes) {
        additions = new LinkedHashMap<>();
        Map<Database, Converted> shared = null;
        try {
            if (!databases.stream().allMatch(types::isSource)) {
                shared = convert(target, changes, true);
                if (!isSame(shared.values())) {
                    shared = null;
                }
            }
        } catch (NotSharedException e) {
            // every database gets its own
        }
        if (shared == null) {
            additions = new LinkedHashMap<>();
        }
        Map<Database, Converted> converted = shared != null ? shared : convert(target, changes, false);
        List<Variant> result = new ArrayList<>(variants(target, converted));
        for (Map<Database, Converted> addition : additions.values()) {
            result.addAll(variants(addition.values().iterator().next().target(), addition));
        }
        return result;
    }

    private Map<Database, Converted> convert(ChangeTarget target, List<Change> changes, boolean shared) {
        Map<Database, Converted> result = new LinkedHashMap<>();
        databases.forEach(database -> result.put(database, new Converter(database, shared).convert(target, changes)));
        return result;
    }

    private static boolean isSame(Collection<Converted> versions) {
        return versions.stream().noneMatch(version -> version.todo() != null)
                && versions.stream().filter(version -> !version.changes().isEmpty()).map(version -> StableIdGenerator.contentOf(version.changes())).distinct().count() <= 1;
    }

    private List<Variant> variants(ChangeTarget idTarget, Map<Database, Converted> versions) {
        Map<Database, Converted> needed = new LinkedHashMap<>(versions);
        needed.values().removeIf(version -> version.changes().isEmpty() && version.todo() == null);
        if (needed.isEmpty()) {
            return List.of();
        }
        if (isSame(needed.values())) {
            Converted version = needed.values().iterator().next();
            return List.of(new Variant(idTarget, version.target(), List.copyOf(needed.keySet()), version.changes(), true, null));
        }
        List<Variant> result = new ArrayList<>();
        needed.forEach((database, version) -> {
            List<Change> changes = version.changes();
            String hash = null;
            if (version.todo() != null) {
                hash = StableIdGenerator.hash(sourceText(idTarget));
                StopChange stop = new StopChange();
                stop.setMessage(version.todo());
                changes = List.of(stop);
                note(WRITTEN_BY_HAND + database.getShortName(), idTarget.describe());
            }
            result.add(new Variant(idTarget, version.target(), List.of(database), changes, needed.size() == 1 && databases.size() == 1, hash));
        });
        return result;
    }

    private String sourceText(ChangeTarget target) {
        DatabaseObject object = target.getObject() == null && target.getKind() == ObjectKind.VIEW ? relations.get(key(target.getRelationName())) : target.getObject();
        if (object instanceof StoredDatabaseLogic<?> logic) {
            return String.valueOf(logic.getBody());
        } else if (object instanceof CheckConstraint check) {
            return String.valueOf(check.getBody());
        } else if (object instanceof View view) {
            return String.valueOf(view.getDefinition());
        } else if (object instanceof Column column) {
            return String.valueOf(column.getDefaultValue());
        } else if (ConstraintOptions.filterOf(object) != null) {
            return target.describe() + " " + target.getColumns() + " WHERE " + ConstraintOptions.filterOf(object);
        }
        return target.describe();
    }

    /**
     * @return how an object that is written in SQL is created on the source database, or null if it is something else
     */
    String sourceSql(ChangeTarget target) {
        DatabaseObject object = target.getObject();
        if (target.getKind() == ObjectKind.VIEW) {
            return relations.get(key(target.getRelationName())) instanceof View view ? sourceSql(view) : null;
        } else if (object instanceof StoredDatabaseLogic<?> || object instanceof CheckConstraint) {
            return sourceSql(object);
        }
        return null;
    }

    private String sourceSql(DatabaseObject object) {
        if (object instanceof View view) {
            String definition = String.valueOf(view.getDefinition()).trim();
            boolean complete = !definition.isEmpty() && SqlTokens.of(definition, source).get(0).isWord("CREATE");
            return complete ? definition : "CREATE VIEW " + source.escapeObjectName(view.getName(), Table.class) + " AS " + definition;
        } else if (object instanceof UserDefinedType type) {
            return "CREATE " + (type.getKind() == UserDefinedType.Kind.DOMAIN ? "DOMAIN " : "TYPE ") + source.escapeObjectName(type.getName(), Table.class) + " " + type.getBody();
        } else if (object instanceof StoredDatabaseLogic<?> logic) {
            return logic.getBody();
        } else if (object instanceof CheckConstraint check) {
            return "ALTER TABLE " + source.escapeObjectName(check.getTableName(), Table.class) + " ADD CONSTRAINT "
                    + source.escapeObjectName(check.getName(), CheckConstraint.class) + " " + check.getBody();
        } else if (object instanceof Table table) {
            return describe(table, source);
        }
        return null;
    }

    /** Leaves out default values, which can contain anything. */
    private String describe(Relation table, Database database) {
        List<String> parts = new ArrayList<>();
        for (Column column : table.getColumns()) {
            if (column.getType() != null) {
                parts.add(database.escapeObjectName(column.getName(), Column.class) + " " + types.forDatabase(column.getType(), database, isInKey(table.getName(), column.getName()))
                        + (Boolean.FALSE.equals(column.isNullable()) ? " NOT NULL" : ""));
            }
        }
        if (table instanceof Table withKey && withKey.getPrimaryKey() != null) {
            parts.add("PRIMARY KEY (" + withKey.getPrimaryKey().getColumns().stream().map(column -> database.escapeObjectName(column.getName(), Column.class)).collect(Collectors.joining(", ")) + ")");
        }
        return "CREATE TABLE " + database.escapeObjectName(table.getName(), Table.class) + " (" + String.join(", ", parts) + ")";
    }

    /**
     * @return the names of everything that an object uses, directly or through something else, in lower case
     */
    Set<String> namesUsedBy(ChangeTarget target) {
        String own = key(target.getName() == null ? target.getRelationName() : target.getName());
        Set<String> found = new LinkedHashSet<>();
        Deque<String> open = new ArrayDeque<>(List.of(String.valueOf(sourceSql(target))));
        if (target.getTableName() != null && target.getKind() != ObjectKind.VIEW) {
            found.add(key(target.getTableName()));
        }
        while (!open.isEmpty()) {
            for (SqlTokens.Token token : SqlTokens.of(open.pop(), source)) {
                String name = key(token.text());
                if (token.isName() && !name.equals(own) && !knownObjects(name).isEmpty() && found.add(name)) {
                    knownObjects(name).stream().filter(object -> !(object instanceof Table)).forEach(object -> open.push(String.valueOf(sourceSql(object))));
                }
            }
        }
        return found;
    }

    private List<? extends DatabaseObject> knownObjects(String name) {
        DatabaseObject object = relations.containsKey(name) ? relations.get(name) : customTypes.get(name);
        return routines.containsKey(name) ? routines.get(name) : object == null ? List.of() : List.of(object);
    }

    /**
     * @return what an object uses, as it is on the source and, where that is known, on the target
     */
    List<DatabaseObjectTranslator.Definition> definitionsFor(ChangeTarget target, Database database) {
        List<DatabaseObjectTranslator.Definition> result = new ArrayList<>();
        for (String name : namesUsedBy(target)) {
            for (DatabaseObject object : knownObjects(name)) {
                String there = null;
                String nameThere = object.getName();
                if (object instanceof Table table) {
                    there = describe(table, database);
                } else if (object instanceof View view && !missingViews.getOrDefault(database, Set.of()).contains(name)) {
                    there = "-- the view has the same columns: " + view.getColumns().stream().map(Column::getName).collect(Collectors.joining(", "));
                } else if (object instanceof UserDefinedType type && type.getKind() != UserDefinedType.Kind.COMPOSITE && type.getKind() != UserDefinedType.Kind.TABLE) {
                    there = "-- not there, columns of this type are " + types.forDatabase(new DataType(type.getName()), database, false);
                } else if (object instanceof StoredDatabaseLogic<?> routine && routines.containsKey(name)) {
                    nameThere = nameOfRoutine(routineName(routine), arguments(routine), database);
                }
                result.add(new DatabaseObjectTranslator.Definition(object.getObjectTypeName(), nameThere, sourceSql(object), there));
            }
        }
        return result;
    }

    private static String arguments(StoredDatabaseLogic<?> routine) {
        String arguments = routine instanceof liquibase.structure.core.Function function ? function.getArguments()
                : routine instanceof StoredProcedure procedure ? procedure.getArguments() : null;
        return arguments == null ? "" : arguments;
    }

    /**
     * Only PostgreSQL can have several functions with one name. Elsewhere the first keeps it and the others get their own,
     * because otherwise the check whether they exist would find the first one.
     */
    private String nameOfRoutine(String name, String arguments, Database database) {
        List<StoredDatabaseLogic<?>> sameName = routines.getOrDefault(key(name), List.of());
        if (PortableTypes.isPostgres(database) || arguments == null || sameName.size() < 2 || arguments(sameName.get(0)).equals(arguments)) {
            return name;
        }
        String unique = name + "_" + arguments.replaceAll("\\W+", "_").replaceAll("_$", "");
        return shorten(unique);
    }

    static String shorten(String name) {
        return name == null || name.length() <= MAX_NAME_LENGTH ? name : name.substring(0, MAX_NAME_LENGTH - 7) + "_" + StableIdGenerator.hash(name).substring(0, 6);
    }

    /**
     * Tells that somebody wrote a version after all.
     */
    void isWritten(ChangeTarget idTarget, Database database) {
        Set<String> open = summary.getOrDefault(WRITTEN_BY_HAND + database.getShortName(), new HashSet<>());
        open.remove(idTarget.describe());
        if (open.isEmpty()) {
            summary.remove(WRITTEN_BY_HAND + database.getShortName());
        }
    }

    private static String routineName(DatabaseObject object) {
        return object instanceof liquibase.structure.core.Function function ? function.getFunctionName()
                : object instanceof StoredProcedure procedure ? StoredProcedure.getProcedureName(procedure) : object.getName();
    }

    /**
     * @return the names of all objects in lower case
     */
    Set<String> knownNames() {
        Set<String> result = new HashSet<>(relations.keySet());
        result.addAll(routineNames);
        result.addAll(customTypes.keySet());
        result.addAll(triggerNames);
        return result;
    }

    /**
     * Tells that a view exists after all, so that others can use it.
     */
    void addView(Database database, String name) {
        missingViews.getOrDefault(database, new HashSet<>()).remove(key(name));
    }

    private void note(String topic, String object) {
        summary.computeIfAbsent(topic, name -> new LinkedHashSet<>()).add(object);
    }

    /**
     * @return what the user has to know about the changelog
     */
    public List<String> getSummary() {
        return summary.entrySet().stream().map(entry -> entry.getKey() + ": " + String.join(", ", entry.getValue())).toList();
    }

    boolean isRowVersion(Column column) {
        return types.read(column.getType()).kind() == PortableTypes.Kind.ROW_VERSION;
    }

    /**
     * @param actual the column in the only database that this planner is for
     * @return whether it has the type that the changelog would give it
     */
    boolean hasConvertedType(Column column, Column actual) {
        return types.isConvertedTo(column.getType(), actual.getType(), databases.get(0), isInKey(name(column.getRelation()), column.getName()));
    }

    /**
     * @param actual the column in the only database that this planner is for
     * @return whether it has the default value that the changelog would give it, or any if that can't be converted
     */
    boolean hasConvertedDefault(Column column, Column actual) {
        if (column.isAutoIncrement() && actual.isAutoIncrement()) {
            return true;
        }
        Database database = databases.get(0);
        ColumnConfig config = new ColumnConfig(column);
        additions = new LinkedHashMap<>();
        PortableTypes.Type type = types.read(column.getType());
        new Converter(database, false).convertDefault(name(column.getRelation()), config, column, type);
        Object expected = config.getDefaultValueObject();
        if (!additions.isEmpty()) {
            return actual.getDefaultValue() != null;
        } else if (expected == null || actual.getDefaultValue() == null) {
            return expected == actual.getDefaultValue();
        } else if (expected instanceof SequenceNextValueFunction next) {
            return actual.getDefaultValue().toString().toLowerCase(Locale.ROOT).contains(key(next.getValue()));
        }
        return PortableDefaults.normalize(expected, type, database).equals(PortableDefaults.normalize(actual.getDefaultValue(), type, database));
    }

    private Column findColumn(String table, String name) {
        Relation relation = table == null ? null : relations.get(key(table));
        return relation == null ? null : relation.getColumns().stream().filter(column -> column.getName().equalsIgnoreCase(name)).findFirst().orElse(null);
    }

    private boolean isInKey(String table, String column) {
        return keyColumns.contains(key(table, column));
    }

    static Change copy(Change original) {
        Change copy = Scope.getCurrentScope().getSingleton(ChangeFactory.class).create(original.getSerializedObjectName());
        try {
            copy.load(original.serialize(), Scope.getCurrentScope().getResourceAccessor());
        } catch (ParsedNodeException e) {
            throw new UnexpectedLiquibaseException(e);
        }
        for (String attribute : List.of(ChangeTarget.ATTRIBUTE, ChangeSetPostProcessor.SOURCE_TABLE_ATTRIBUTE, ChangeSetPostProcessor.ZONED_COLUMNS_ATTRIBUTE, ChangeSetPostProcessor.NO_TRANSACTION_ATTRIBUTE, COLUMNS_CHANGED_ATTRIBUTE)) {
            if (original.get(attribute, Object.class) != null) {
                copy.set(attribute, original.get(attribute, Object.class));
            }
        }
        return copy;
    }

    /**
     * Writes changes for one database.
     */
    private class Converter {
        private final Database database;
        private final boolean shared;
        private final boolean isSource;

        /**
         * @param shared whether all databases should get the same, in which case what the source database gets has to
         *               change as well
         */
        Converter(Database database, boolean shared) {
            this.database = database;
            this.shared = shared;
            this.isSource = types.isSource(database);
        }

        Converted convert(ChangeTarget target, List<Change> changes) {
            if (SCHEMA_LOGIC.contains(target.getKind())) {
                return convertLogic(target, changes);
            }
            if (isSource && !shared) {
                return Converted.to(target, changes);
            }
            List<Change> result = new ArrayList<>();
            for (Change change : changes) {
                if (change instanceof CreateViewChange view) {
                    String query = portable(view.getSelectQuery(), Boolean.TRUE.equals(view.getFullDefinition()));
                    if (query == null) {
                        missingViews.computeIfAbsent(database, name -> new HashSet<>()).add(key(view.getViewName()));
                        return todo(target);
                    }
                    CreateViewChange converted = (CreateViewChange) copy(view);
                    converted.set(ChangeTarget.ATTRIBUTE, null);
                    converted.setSelectQuery(query);
                    if (source instanceof MySQLDatabase && "VIEW".equals(converted.getRemarks())) {
                        converted.setRemarks(null); // not a remark, MySQL reports this for every view
                    }
                    boolean replaces = target.getAction() == ChangeTarget.Action.REPLACE;
                    if (replaces && PortableTypes.isPostgres(database) && view.get(COLUMNS_CHANGED_ATTRIBUTE, false) && changes.stream().noneMatch(DropViewChange.class::isInstance)) {
                        DropViewChange drop = new DropViewChange();
                        drop.setViewName(view.getViewName());
                        drop.setIfExists(true);
                        result.add(drop);
                    }
                    result.add(converted);
                } else if (hasOptions(change)) {
                    if (shared) {
                        throw new NotSharedException();
                    }
                    ChangeTarget own = ChangeTarget.of(change);
                    if (own.getObject() instanceof Index index) {
                        Change converted = convertFiltered(own, index);
                        if (converted == null) {
                            return todo(target.getObject() == null ? target.withoutQuery().of(index) : target);
                        }
                        result.add(converted);
                    } else if (!ConstraintOptions.isDisabled(own.getObject())) {
                        note("Checks existing rows as well on " + database.getShortName(), own.describe());
                        result.add(convert(change.get(ConstraintOptions.STANDARD_CHANGE_ATTRIBUTE, Change.class)));
                    } else if (change.get(ConstraintOptions.STANDARD_CHANGE_ATTRIBUTE, Object.class) != null) {
                        note("Left out on " + database.getShortName() + ", because it isn't enforced", own.describe());
                    }
                } else {
                    Change converted = convert(change);
                    if (converted != null) {
                        result.add(converted);
                    }
                }
            }
            if (result.isEmpty()) {
                return Converted.nothing();
            }
            ChangeTarget renamed = result.stream().map(ChangeTarget::of).filter(Objects::nonNull).findFirst().orElse(target);
            boolean asBefore = target.getAction() != ChangeTarget.Action.REPLACE && renamed.getAction() == target.getAction();
            return Converted.to(asBefore ? renamed : target.withoutQuery(), result);
        }

        private boolean hasOptions(Change change) {
            ChangeTarget own = change.get(ChangeTarget.ATTRIBUTE, ChangeTarget.class);
            return change instanceof RawSQLChange && own != null && (own.getObject() instanceof Index || own.getObject() instanceof ForeignKey);
        }

        /**
         * Creates an index on some of the rows. A unique index has to keep to those, for any other it only saves space.
         *
         * @return null if that can't be converted
         */
        private Change convertFiltered(ChangeTarget target, Index index) {
            String table = target.getTableName();
            if (index.getColumns().stream().anyMatch(column -> findColumn(table, column.getName()) == null)) {
                return null; // on an expression
            }
            boolean unique = Boolean.TRUE.equals(index.isUnique());
            String filter = PortableSql.convert(ConstraintOptions.filterOf(index), source, database, new KnownNames(Set.of(key(table)), null));
            if (filter != null && database instanceof MSSQLDatabase) {
                filter = asMssqlFilter(filter);
            }
            boolean filtered = filter != null && (unique || !(database instanceof MySQLDatabase));
            if (!filtered && unique) {
                return null;
            }
            List<String> columns = new ArrayList<>();
            for (Column column : index.getColumns()) {
                String name = database.escapeObjectName(column.getName(), Column.class);
                if (filtered && database instanceof MySQLDatabase && columns.isEmpty()) {
                    name = "((CASE WHEN " + filter + " THEN " + name + " END))"; // rows with null here are never duplicates
                }
                columns.add(name + (Boolean.TRUE.equals(column.getDescending()) ? " DESC" : ""));
            }
            if (!filtered) {
                note("Index on all rows on " + database.getShortName(), target.describe());
            }
            ChangeTarget renamed = target.as(target.getAction()).named(indexName(table, target.getName(), false));
            return ConstraintOptions.sql(renamed, "CREATE " + (unique ? "UNIQUE " : "") + "INDEX " + database.escapeObjectName(renamed.getName(), Index.class) + " ON "
                    + database.escapeObjectName(table, Table.class) + " (" + String.join(", ", columns) + ")"
                    + (filtered && !(database instanceof MySQLDatabase) ? " WHERE " + filter : ""));
        }

        /**
         * @return the condition if SQL Server accepts it on an index, where it allows little more than comparisons with
         * constants, else null
         */
        private String asMssqlFilter(String condition) {
            List<SqlTokens.Token> tokens = SqlTokens.of(condition, database);
            for (int i = 0; i < tokens.size(); i++) {
                SqlTokens.Token token = tokens.get(i);
                boolean notNull = token.isWord("NOT") && i > 0 && tokens.get(i - 1).isWord("IS");
                if (Stream.of("OR", "LIKE", "BETWEEN", "CASE", "EXISTS").anyMatch(token::isWord) || (token.isWord("NOT") && !notNull)) {
                    return null;
                }
            }
            return condition;
        }

        /**
         * @return what to run instead, or null if this database needs nothing
         */
        private Change convert(Change original) {
            Change change = copy(original);
            if (change instanceof CreateTableChange table) {
                table.getColumns().forEach(column -> convertColumn(table.getTableName(), column));
                if (!isSource) {
                    table.setTablespace(null);
                    table.setPartitionBy(null);
                    table.setTableType(null);
                }
                addMissingKey(table);
            } else if (change instanceof AddColumnChange add) {
                add.getColumns().forEach(column -> convertColumn(add.getTableName(), column));
            } else if (change instanceof ModifyDataTypeChange modify) {
                modify.setNewDataType(type(modify.getTableName(), modify.getColumnName(), modify.getNewDataType()));
            } else if (change instanceof AddNotNullConstraintChange add) {
                add.setColumnDataType(type(add.getTableName(), add.getColumnName(), add.getColumnDataType()));
            } else if (change instanceof DropNotNullConstraintChange drop) {
                drop.setColumnDataType(type(drop.getTableName(), drop.getColumnName(), drop.getColumnDataType()));
            } else if (change instanceof AddAutoIncrementChange add) {
                add.setColumnDataType(type(add.getTableName(), add.getColumnName(), add.getColumnDataType()));
            } else if (change instanceof DropDefaultValueChange drop) {
                drop.setColumnDataType(type(drop.getTableName(), drop.getColumnName(), drop.getColumnDataType()));
            } else if (change instanceof RenameColumnChange rename) {
                rename.setColumnDataType(type(rename.getTableName(), rename.getNewColumnName(), rename.getColumnDataType()));
            } else if (change instanceof AddDefaultValueChange add) {
                return convertDefault(add);
            } else if (change instanceof AddForeignKeyConstraintChange key && database instanceof MySQLDatabase && !isSource && refersToItself(key)) {
                note("Left out on mysql, because every row refers to itself", ChangeTarget.of(change).describe());
                return null;
            } else if (change instanceof CreateIndexChange || change instanceof AddPrimaryKeyChange || change instanceof AddUniqueConstraintChange
                    || change instanceof AddForeignKeyConstraintChange || change instanceof DropIndexChange || change instanceof DropUniqueConstraintChange
                    || change instanceof DropForeignKeyConstraintChange || change instanceof DropPrimaryKeyChange) {
                convertConstraint(change);
            } else if (change instanceof CreateSequenceChange || change instanceof AlterSequenceChange || change instanceof DropSequenceChange) {
                if (database instanceof MySQLDatabase) {
                    note("Not for mysql, which has no sequences", ChangeTarget.of(change).describe());
                    return null;
                }
            } else if (change instanceof InsertDataChange insert) {
                insert.getColumns().forEach(column -> convertValue(insert, column));
            }
            return change;
        }

        private boolean refersToItself(AddForeignKeyConstraintChange key) {
            return key(key.getBaseTableName(), key.getBaseColumnNames().replace(" ", "")).equals(key(key.getReferencedTableName(), key.getReferencedColumnNames().replace(" ", "")));
        }

        private void convertValue(InsertDataChange row, ColumnConfig value) {
            if (BinaryValue.isBinary(value.getValueComputed())) {
                value.setValueComputed(BinaryValue.convert(value.getValueComputed(), database));
            } else if (databases.stream().anyMatch(MySQLDatabase.class::isInstance)) {
                joinTimeZone(row, value);
            }
        }

        /** MySQL reads 10:00+03:00 but not 10:00 +03:00. The others read both. */
        private void joinTimeZone(InsertDataChange row, ColumnConfig value) {
            Set<?> zoned = row.get(ChangeSetPostProcessor.ZONED_COLUMNS_ATTRIBUTE, Set.class);
            if (value.getValue() != null && zoned != null && zoned.contains(value.getName())) {
                value.setValue(value.getValue().replaceFirst(" ([+-]\\d\\d:\\d\\d)$", "$1"));
            }
        }

        private String type(String table, String name, String original) {
            Column column = findColumn(table, name);
            if (original == null || column == null) {
                return original;
            }
            return type(column, isInKey(table, name));
        }

        private String type(Column column, boolean inKey) {
            if (!shared) {
                return types.forDatabase(column.getType(), database, inKey);
            }
            String type = sharedTypes.computeIfAbsent(column, key -> Optional.ofNullable(types.forAll(column.getType(), databases, inKey))
                    .or(() -> Optional.ofNullable(types.asProperty(column.getType(), databases, inKey, properties)))).orElse(null);
            if (type == null) {
                throw new NotSharedException();
            }
            return type;
        }

        private void convertColumn(String table, ColumnConfig config) {
            Column column = findColumn(table, config.getName());
            if (column == null || column.getType() == null) {
                return;
            }
            PortableTypes.Type type = types.read(column.getType());
            config.setType(type(column, isInKey(table, config.getName())));
            if (!isSource && PortableTypes.becomesText(type)) {
                note("Stored as text on " + database.getShortName(), table + "." + config.getName() + " (" + types.sourceName(column.getType()) + ")");
            }
            if (!isSource && !PortableTypes.isPostgres(database) && type.isText() && isInKey(table, config.getName())) {
                note("Limited to " + PortableTypes.KEY_LENGTH + " characters on " + database.getShortName() + ", because it is in a key or index", table + "." + config.getName());
            }
            if (!isSource && !shared) {
                config.setDefaultValueConstraintName(null); // only SQL Server uses it
            }
            if ((!isSource || shared) && config.getConstraints() != null && "PRIMARY".equals(config.getConstraints().getPrimaryKeyName())) {
                config.getConstraints().setPrimaryKeyName(null); // the name of every primary key on MySQL
            }
            if (!isSource) {
                if (config.getConstraints() != null && !(database instanceof MSSQLDatabase)) {
                    config.getConstraints().setPrimaryKeyName(shorten(config.getConstraints().getPrimaryKeyName()));
                    config.getConstraints().setUniqueConstraintName(shorten(config.getConstraints().getUniqueConstraintName()));
                }
            }
            if (!isSource && type.kind() == PortableTypes.Kind.ROW_VERSION) {
                // nothing fills it in here
                config.setConstraints(null);
                note("Not updated automatically on " + database.getShortName(), table + "." + config.getName() + " (rowversion)");
            }
            convertDefault(table, config, column, type);
            addValueChecks(table, column, type);
        }

        private void convertDefault(String table, ColumnConfig config, Column column, PortableTypes.Type type) {
            UserDefinedType custom = type.custom();
            String inherited = custom == null ? null : custom.getAttribute("default", String.class);
            boolean hasDefault = config.getDefaultValueObject() != null;
            if (!hasDefault && inherited != null && !(isSource && !shared)) {
                if (shared) {
                    throw new NotSharedException(); // the source database has it in the type
                }
                config.setDefaultValueComputed(new DatabaseFunction(inherited));
            }
            DatabaseFunction function = config.getDefaultValueComputed();
            if (config.getDefaultValueSequenceNext() != null) {
                function = config.getDefaultValueSequenceNext();
            }
            if (function != null) {
                convertFunction(table, config, column, type, function);
            } else if (database instanceof MySQLDatabase && config.getDefaultValue() != null && type.isText() && !isInKey(table, config.getName()) && !isSource) {
                // MySQL only allows an expression here
                config.setDefaultValueComputed(new DatabaseFunction("('" + config.getDefaultValue().replace("\\", "\\\\").replace("'", "''") + "')"));
                config.setDefaultValue(null);
            } else if (type.kind() == PortableTypes.Kind.BOOLEAN && config.getDefaultValueNumeric() != null) {
                config.setDefaultValueBoolean(config.getDefaultValueNumeric().intValue() != 0);
                config.setDefaultValueNumeric((Number) null);
            }
        }

        private void convertFunction(String table, ColumnConfig config, Column column, PortableTypes.Type type, DatabaseFunction function) {
            if (isSource && !shared) {
                return;
            }
            if (type.kind() == PortableTypes.Kind.BOOLEAN && String.valueOf(function.getValue()).matches("(?i)'?(?:true|false|1|0)'?")) {
                config.setDefaultValueComputed(null);
                config.setDefaultValueBoolean(function.getValue().matches("(?i)'?(?:true|1)'?"));
                return;
            }
            if (function instanceof SequenceNextValueFunction) {
                if (database instanceof MySQLDatabase) {
                    config.setDefaultValueSequenceNext(null);
                    config.setDefaultValueComputed(null);
                    if (singleKeyColumns.contains(key(table, config.getName()))) {
                        config.setAutoIncrement(true);
                    } else {
                        addMissingDefault(table, column, function.toString());
                    }
                }
                return;
            }
            String sql = function.getValue();
            String converted = shared ? sharedDefault(sql, column, type) : defaultFor(database, sql, type);
            if (converted != null) {
                config.setDefaultValueComputed(new DatabaseFunction(converted));
            } else if (shared) {
                throw new NotSharedException();
            } else {
                config.setDefaultValueComputed(null);
                addMissingDefault(table, column, sql);
            }
        }

        private String defaultFor(Database database, String sql, PortableTypes.Type type) {
            String converted = PortableDefaults.convert(sql, type, database);
            if (converted != null) {
                return converted;
            }
            String expression = PortableSql.convert(sql, source, database, new KnownNames(Set.of(), null));
            return expression == null ? null : expression.matches("'(?:[^']|'')*'|[0-9.]+") && !(database instanceof MySQLDatabase && type.isText()) ? expression : "(" + expression + ")";
        }

        /**
         * @return a default value that is right on every database, or null if there is none
         */
        private String sharedDefault(String sql, Column column, PortableTypes.Type type) {
            Map<Database, String> versions = new LinkedHashMap<>();
            databases.forEach(target -> versions.put(target, defaultFor(target, sql, type)));
            if (versions.containsValue(null)) {
                return null;
            }
            boolean isKnown = PortableDefaults.convert(sql, type, source) != null;
            if (new HashSet<>(versions.values()).size() == 1 && (!isKnown || PortableDefaults.isWrittenAs(versions.get(database), sql, source))) {
                return versions.get(database);
            }
            if (!isKnown || databases.size() == 1) {
                return null;
            }
            versions.replaceAll((target, version) -> types.isSource(target) ? sql : version);
            return properties.define(PortableDefaults.nameOf(sql, types.sourceName(column.getType())), versions);
        }

        private void addMissingDefault(String table, Column column, String sql) {
            if (shared) {
                throw new NotSharedException();
            }
            ChangeTarget target = new ChangeTarget(ChangeTarget.Action.CREATE, ObjectKind.COLUMN_DEFAULT).on(table).withColumns(List.of(column.getName())).of(column);
            add(target, Converted.todo(target, "Column " + column.getName() + " of table " + table + " has the default value " + sql + " on " + source.getShortName()
                    + ", which can't be converted for " + database.getShortName() + ". Replace this <stop> with the SQL that sets a default value, or set it by hand, and run the update again."));
        }

        /**
         * Adds a column whose value is worked out from others. If that can't be converted, the column is still there for
         * whatever uses it.
         */
        private void addComputed(ComputedColumn added) {
            Column column = added.column();
            String table = added.table();
            String original = added.computed().expression();
            String expression = isSource ? original : PortableSql.convert(original, source, database, new KnownNames(Set.of(key(table)), null));
            if (expression != null && !isSource && database instanceof MSSQLDatabase && types.read(column.getType()).kind() == PortableTypes.Kind.BOOLEAN) {
                // SQL Server has no column that is a condition. MySQL's may as well be a number.
                expression = PortableTypes.isPostgres(source) ? "CAST(CASE WHEN " + expression + " THEN 1 WHEN NOT (" + expression + ") THEN 0 END AS bit)" : null;
            }
            String type = types.forDatabase(column.getType(), database, isInKey(table, column.getName()));
            boolean required = Boolean.FALSE.equals(column.isNullable());
            StringBuilder sql = new StringBuilder("ALTER TABLE " + database.escapeObjectName(table, Table.class) + " ADD " + database.escapeObjectName(column.getName(), Column.class));
            if (expression == null) {
                sql.append(' ').append(type);
            } else if (database instanceof MSSQLDatabase) {
                boolean stored = added.computed().stored();
                sql.append(" AS (").append(expression).append(')').append(stored ? " PERSISTED" : "").append(stored && required ? " NOT NULL" : "");
            } else {
                boolean stored = added.computed().stored() || PortableTypes.isPostgres(database);
                sql.append(' ').append(type).append(" GENERATED ALWAYS AS (").append(expression).append(')').append(stored ? " STORED" : " VIRTUAL").append(required ? " NOT NULL" : "");
            }
            if (added.constraints() != null && Boolean.TRUE.equals(added.constraints().isUnique())) {
                sql.append(" UNIQUE");
            }
            List<Change> changes = new ArrayList<>();
            if (database instanceof MySQLDatabase) {
                if (column.getRemarks() != null) {
                    sql.append(" COMMENT ").append(CatalogQueries.literal(column.getRemarks().replace("\\", "\\\\")));
                }
                String previous = previousColumn(table, column);
                sql.append(previous == null ? " FIRST" : " AFTER " + database.escapeObjectName(previous, Column.class));
            }
            changes.add(sql(sql.toString()));
            if (column.getRemarks() != null && !(database instanceof MySQLDatabase)) {
                SetColumnRemarksChange remarks = new SetColumnRemarksChange();
                remarks.setTableName(table);
                remarks.setColumnName(column.getName());
                remarks.setRemarks(column.getRemarks());
                changes.add(remarks);
            }
            ChangeTarget target = new ChangeTarget(ChangeTarget.Action.CREATE, ObjectKind.COLUMN).on(table).withColumns(List.of(column.getName())).of(column);
            add(target, Converted.to(target, changes));
            if (expression == null) {
                ChangeTarget todo = new ChangeTarget(ChangeTarget.Action.CREATE, ObjectKind.COLUMN_DEFAULT).on(table).withColumns(List.of(column.getName())).of(column);
                add(todo, Converted.todo(todo, "Column " + column.getName() + " of table " + table + " is computed as " + original + " on " + source.getShortName()
                        + ", which can't be converted for " + database.getShortName() + ", so it is an ordinary column for now. Replace this <stop> with the SQL that computes it, or change it by hand, and run the update again."));
            }
        }

        private String previousColumn(String table, Column column) {
            String previous = null;
            for (Column other : relations.get(key(table)).getColumns()) {
                if (other.getName().equals(column.getName())) {
                    return previous;
                }
                previous = other.getName();
            }
            return previous;
        }

        private Change convertDefault(AddDefaultValueChange add) {
            Column column = findColumn(add.getTableName(), add.getColumnName());
            if (column == null) {
                return add;
            }
            // the same rules as for a new column
            ColumnConfig config = new ColumnConfig();
            config.setName(add.getColumnName());
            config.setDefaultValue(add.getDefaultValue());
            config.setDefaultValueNumeric(add.getDefaultValueNumeric());
            config.setDefaultValueDate(add.getDefaultValueDate());
            config.setDefaultValueBoolean(add.getDefaultValueBoolean());
            config.setDefaultValueComputed(add.getDefaultValueComputed());
            config.setDefaultValueSequenceNext(add.getDefaultValueSequenceNext());
            PortableTypes.Type type = types.read(column.getType());
            convertDefault(add.getTableName(), config, column, type);
            if (config.getDefaultValueObject() == null) {
                return null;
            }
            add.setDefaultValue(config.getDefaultValue());
            add.setDefaultValueNumeric(config.getDefaultValueNumeric() == null ? null : config.getDefaultValueNumeric().toString());
            add.setDefaultValueDate(config.getDefaultValueDate() == null ? null : add.getDefaultValueDate());
            add.setDefaultValueBoolean(config.getDefaultValueBoolean());
            add.setDefaultValueComputed(config.getDefaultValueComputed());
            add.setDefaultValueSequenceNext(config.getDefaultValueSequenceNext());
            add.setColumnDataType(type(add.getTableName(), add.getColumnName(), add.getColumnDataType()));
            return add;
        }

        /**
         * MySQL only accepts a column that counts up if it is a key from the start.
         */
        private void addMissingKey(CreateTableChange table) {
            if (!(database instanceof MySQLDatabase) || isSource) {
                return;
            }
            for (ColumnConfig column : table.getColumns()) {
                ConstraintsConfig constraints = column.getConstraints();
                if (Boolean.TRUE.equals(column.isAutoIncrement()) && (constraints == null || !Boolean.TRUE.equals(constraints.isPrimaryKey()))) {
                    if (constraints == null) {
                        constraints = new ConstraintsConfig();
                        column.setConstraints(constraints);
                    }
                    if (singleKeyColumns.contains(key(table.getTableName(), column.getName()))) {
                        constraints.setPrimaryKey(true);
                    } else {
                        constraints.setUnique(true);
                    }
                }
            }
        }

        private void convertConstraint(Change change) {
            if (change instanceof CreateIndexChange index) {
                index.setIndexName(indexName(index.getTableName(), index.getIndexName(), false));
                if (!isSource) {
                    index.setClustered(null);
                    index.setTablespace(null);
                    index.getColumns().removeIf(column -> Boolean.TRUE.equals(column.getIncluded()));
                    if (index.getColumns().stream().anyMatch(column -> Boolean.TRUE.equals(column.getComputed()))) {
                        note("Index on an expression to check on " + database.getShortName(), index.getIndexName());
                    }
                }
            } else if (change instanceof AddPrimaryKeyChange key) {
                key.setConstraintName("PRIMARY".equals(key.getConstraintName()) ? null : indexName(key.getTableName(), key.getConstraintName(), true));
                if (!isSource) {
                    key.setClustered(null);
                    key.setTablespace(null);
                    key.setForIndexName(null);
                }
            } else if (change instanceof AddUniqueConstraintChange unique) {
                unique.setConstraintName(indexName(unique.getTableName(), unique.getConstraintName(), true));
                if (!isSource) {
                    unique.setClustered(null);
                    unique.setTablespace(null);
                    unique.setForIndexName(null);
                    if (!PortableTypes.isPostgres(database)) {
                        unique.setDeferrable(null);
                        unique.setInitiallyDeferred(null);
                    }
                }
            } else if (change instanceof AddForeignKeyConstraintChange key) {
                key.setConstraintName(constraintName(key.getBaseTableName(), key.getConstraintName(), repeatedForeignKeyNames));
                if ((!PortableTypes.isPostgres(database) && !isSource) || !Boolean.TRUE.equals(key.getDeferrable())) {
                    key.setDeferrable(null); // the same as false, which not every database reports
                    key.setInitiallyDeferred(null);
                }
            } else if (change instanceof DropIndexChange index) {
                index.setIndexName(indexName(index.getTableName(), index.getIndexName(), false));
            } else if (change instanceof DropUniqueConstraintChange unique) {
                unique.setConstraintName(indexName(unique.getTableName(), unique.getConstraintName(), true));
            } else if (change instanceof DropForeignKeyConstraintChange key) {
                key.setConstraintName(constraintName(key.getBaseTableName(), key.getConstraintName(), repeatedForeignKeyNames));
            }
        }

        /**
         * On PostgreSQL an index name can be used only once in a schema, on SQL Server that goes for constraints.
         */
        private String indexName(String table, String name, boolean constraint) {
            boolean unique = PortableTypes.isPostgres(database) || (constraint && database instanceof MSSQLDatabase);
            return constraintName(table, name, unique ? repeatedIndexNames : Set.of());
        }

        private String constraintName(String table, String name, Set<String> repeated) {
            if (isSource || name == null) {
                return name;
            }
            String unique = repeated.contains(key(name)) ? table + "_" + name : name;
            return database instanceof MSSQLDatabase ? unique : shorten(unique);
        }

        private Converted convertLogic(ChangeTarget target, List<Change> changes) {
            if (target.getKind() == ObjectKind.CHECK_CONSTRAINT && target.getObject() instanceof CheckConstraint check) {
                return convertCheck(target, check, changes);
            }
            if (isSource) {
                return Converted.to(target, changes);
            }
            if (target.getKind() == ObjectKind.TYPE_VALUE) {
                addEnumValues(target);
                return Converted.nothing();
            }
            if (target.getAction() == ChangeTarget.Action.DROP) {
                return convertDrop(target);
            }
            if (target.getKind() == ObjectKind.TYPE && target.getAction() == ChangeTarget.Action.CREATE && target.getObject() instanceof UserDefinedType type
                    && type.getKind() != UserDefinedType.Kind.COMPOSITE && type.getKind() != UserDefinedType.Kind.TABLE) {
                return Converted.nothing(); // the columns get what is behind it
            }
            if (target.getObject() instanceof liquibase.structure.core.Function function && returnsTrigger(function)) {
                return Converted.nothing(); // other databases have the code in the trigger itself
            }
            return todo(withUniqueName(target));
        }

        private ChangeTarget withUniqueName(ChangeTarget target) {
            String name = target.getName();
            if (target.getKind() == ObjectKind.TRIGGER && !PortableTypes.isPostgres(database)) {
                name = constraintName(target.getTableName(), name, repeatedTriggerNames);
            } else if (target.getSignature() != null) {
                name = nameOfRoutine(name, target.getSignature(), database);
            }
            return target.withoutQuery().as(target.getAction()).named(name);
        }

        private boolean returnsTrigger(liquibase.structure.core.Function function) {
            List<SqlTokens.Token> tokens = PortableTypes.isPostgres(source) && function.getBody() != null ? SqlTokens.of(function.getBody(), source) : List.of();
            for (int i = 0; i + 1 < tokens.size(); i++) {
                if (tokens.get(i).isWord("RETURNS")) {
                    return tokens.get(i + 1).isWord("trigger");
                }
            }
            return false;
        }

        private Converted convertDrop(ChangeTarget target) {
            if (target.getKind() == ObjectKind.TYPE || (target.getSignature() != null && routineNames.contains(key(target.getName())))) {
                return Converted.nothing(); // nothing there, or another function with the same name is still needed
            }
            target = withUniqueName(target);
            String name = database.escapeObjectName(target.getName(), Table.class);
            String table = target.getKind() == ObjectKind.TRIGGER && PortableTypes.isPostgres(database)
                    ? " ON " + database.escapeObjectName(target.getTableName(), Table.class) : "";
            return Converted.to(target.withoutQuery().withSignature(null),
                    List.of(sql("DROP " + target.getKind().name() + " " + name + table)));
        }

        private Converted convertCheck(ChangeTarget target, CheckConstraint check, List<Change> changes) {
            if (isSource && !shared) {
                return Converted.to(target, changes);
            }
            ChangeTarget renamed = target.withoutQuery().as(target.getAction()).named(constraintName(check.getTableName(), check.getName(), repeatedCheckNames));
            if (target.getAction() == ChangeTarget.Action.DROP) {
                return Converted.to(renamed, List.of(dropCheck(renamed)));
            }
            String body = check.getBody().trim();
            if (check.isDisabled() || body.toUpperCase(Locale.ROOT).endsWith("NOT ENFORCED")) {
                if (shared) {
                    throw new NotSharedException();
                }
                note("Left out on " + database.getShortName() + ", because it isn't enforced", target.describe());
                return Converted.nothing();
            }
            boolean unchecked = !check.isTrusted() || body.toUpperCase(Locale.ROOT).endsWith("NOT VALID");
            if (unchecked && shared) {
                throw new NotSharedException();
            }
            String condition = body.replaceFirst("(?is)^CHECK\\s*", "").replaceFirst("(?i)\\s*(?:NOT VALID|NO INHERIT|NOT FOR REPLICATION)$", "");
            String converted = PortableSql.convert(condition, source, database, new KnownNames(Set.of(key(check.getTableName())), null));
            if (converted == null) {
                return todo(target);
            }
            List<Change> result = new ArrayList<>();
            if (target.getAction() == ChangeTarget.Action.REPLACE) {
                result.add(dropCheck(renamed));
            }
            result.add(addCheck(renamed, converted, unchecked && PortableTypes.isPostgres(database) ? " NOT VALID" : ""));
            return Converted.to(renamed, result);
        }

        private RawSQLChange dropCheck(ChangeTarget target) {
            return sql("ALTER TABLE " + database.escapeObjectName(target.getTableName(), Table.class)
                    + (database instanceof MySQLDatabase && !shared ? " DROP CHECK " : " DROP CONSTRAINT ") + database.escapeObjectName(target.getName(), CheckConstraint.class));
        }

        private RawSQLChange addCheck(ChangeTarget target, String condition, String suffix) {
            boolean enclosed = condition.startsWith("(") && condition.endsWith(")");
            return sql("ALTER TABLE " + database.escapeObjectName(target.getTableName(), Table.class) + " ADD CONSTRAINT "
                    + database.escapeObjectName(target.getName(), CheckConstraint.class) + " CHECK " + (enclosed ? condition : "(" + condition + ")") + suffix);
        }

        /**
         * Keeps the values of a column within what its type allowed.
         */
        private void addValueChecks(String table, Column column, PortableTypes.Type type) {
            if (isSource) {
                return;
            }
            if (type.kind() == PortableTypes.Kind.ENUM && !(database instanceof MySQLDatabase)) {
                ChangeTarget target = checkTarget(table, column.getName(), "", column);
                add(target, Converted.to(target, List.of(addCheck(target, isOneOf(column.getName(), type.values()), ""))));
            }
            List<?> checks = type.custom() == null ? null : type.custom().getAttribute("checks", List.class);
            for (int i = 0; checks != null && i < checks.size(); i++) {
                ChangeTarget target = checkTarget(table, column.getName(), i == 0 ? "" : "_" + (i + 1), type.custom());
                String condition = String.valueOf(checks.get(i)).replaceFirst("(?is)^CHECK\\s*", "");
                String converted = PortableSql.convert(condition, source, database, new KnownNames(Set.of(key(table)), column));
                add(target, converted != null ? Converted.to(target, List.of(addCheck(target, converted, "")))
                        : Converted.todo(target, "The data type " + type.custom().getName() + " of column " + column.getName() + " of table " + table + " requires " + condition
                        + " on " + source.getShortName() + ". Replace this <stop> with the SQL that adds a check constraint " + target.getName() + " for " + database.getShortName()
                        + ", or add it by hand, and run the update again."));
            }
        }

        private ChangeTarget checkTarget(String table, String column, String suffix, DatabaseObject object) {
            String name = "ck_" + table + "_" + column + suffix;
            return new ChangeTarget(ChangeTarget.Action.CREATE, ObjectKind.CHECK_CONSTRAINT).on(table).named(checkNames.contains(key(name)) ? name + "_type" : name).of(object);
        }

        private String isOneOf(String column, List<String> values) {
            return database.escapeObjectName(column, Column.class) + " IN (" + values.stream()
                    .map(value -> (database instanceof MSSQLDatabase && value.chars().anyMatch(c -> c > 127) ? "N" : "") + CatalogQueries.literal(value)).collect(Collectors.joining(", ")) + ")";
        }

        /**
         * An enum got new values. Where it became a part of the columns, those have to change.
         */
        private void addEnumValues(ChangeTarget value) {
            UserDefinedType type = customTypes.get(key(value.getTableName()));
            if (type == null || !changedEnums.add(key(type.getName(), database.getShortName()))) {
                return;
            }
            for (Relation relation : relations.values().stream().sorted(Comparator.comparing(Relation::getName)).toList()) {
                for (Column column : relation instanceof Table ? relation.getColumns() : List.<Column>of()) {
                    if (column.getType() != null && types.read(column.getType()).custom() == type) {
                        addEnumValues(relation.getName(), column, type.getValues());
                    }
                }
            }
        }

        private void addEnumValues(String table, Column column, List<String> values) {
            String alter = "ALTER TABLE " + database.escapeObjectName(table, Table.class);
            String name = database.escapeObjectName(column.getName(), Column.class);
            String sqlType = types.forDatabase(column.getType(), database, false);
            String nullable = Boolean.FALSE.equals(column.isNullable()) ? " NOT NULL" : " NULL";
            if (database instanceof MySQLDatabase) {
                Object defaultValue = column.getDefaultValue();
                ChangeTarget target = new ChangeTarget(ChangeTarget.Action.ALTER, ObjectKind.COLUMN).on(table).withColumns(List.of(column.getName()));
                add(target, Converted.to(target, List.of(sql(alter + " MODIFY " + name + " " + sqlType + nullable
                        + (defaultValue instanceof String text ? " DEFAULT " + CatalogQueries.literal(text) : "")))));
                return;
            }
            ChangeTarget target = checkTarget(table, column.getName(), "", column).as(ChangeTarget.Action.REPLACE);
            add(target, Converted.to(target, List.of(dropCheck(target),
                    sql(alter + (database instanceof MSSQLDatabase ? " ALTER COLUMN " + name + " " + sqlType + nullable : " ALTER COLUMN " + name + " TYPE " + sqlType)),
                    addCheck(target, isOneOf(column.getName(), values), ""))));
        }

        private void add(ChangeTarget target, Converted converted) {
            additions.computeIfAbsent(target.getAction() + " " + target.describe(), name -> new LinkedHashMap<>()).put(database, converted);
        }

        private Converted todo(ChangeTarget target) {
            if (shared) {
                throw new NotSharedException();
            }
            boolean replaces = target.getAction() == ChangeTarget.Action.REPLACE;
            boolean noTypes = target.getKind() == ObjectKind.TYPE && database instanceof MySQLDatabase;
            String where = databases.stream().anyMatch(types::isSource) ? " Its source is in the changeset for " + source.getShortName() + "." : " Its source is: " + sourceText(target);
            String message = "The " + target.describe() + (replaces ? " changed" : " was written") + " for " + source.getShortName() + " and can't be converted for " + database.getShortName() + ". "
                    + (noTypes ? "MySQL has no custom data types, so replace this <stop> with <empty/> once nothing needs it, and run the update again."
                    : "Replace this <stop> with SQL for " + database.getShortName() + (replaces ? "" : ", or create it by hand,") + " and run the update again.") + where;
            return Converted.todo(target.withoutQuery().withSignature(null), message);
        }

        private String portable(String query, boolean fullDefinition) {
            if (query == null || fullDefinition) {
                return null;
            }
            Set<String> mentioned = SqlTokens.of(query, source).stream().filter(SqlTokens.Token::isName).map(token -> key(token.text())).collect(Collectors.toSet());
            String converted = PortableSql.convert(query, source, database, new KnownNames(mentioned, null));
            if (converted == null && shared) {
                throw new NotSharedException();
            }
            return converted;
        }

        private RawSQLChange sql(String sql) {
            RawSQLChange change = new RawSQLChange(sql);
            change.setSplitStatements(false);
            change.setStripComments(false);
            return change;
        }

        /**
         * The names that can be used in the SQL that is being converted.
         */
        private class KnownNames implements PortableSql.Names {
            private final Set<String> mentioned;
            /** What VALUE stands for in the check of a domain, or null. */
            private final Column value;

            KnownNames(Set<String> mentioned, Column value) {
                this.mentioned = mentioned;
                this.value = value;
            }

            @Override
            public String relation(String name) {
                Relation relation = mentioned.contains(key(name)) ? relations.get(key(name)) : null;
                boolean missing = missingViews.getOrDefault(database, Set.of()).contains(key(name));
                return relation == null || missing ? null : relation.getName();
            }

            @Override
            public List<Column> columns(String name) {
                if (value != null && name.equalsIgnoreCase("value")) {
                    return List.of(value);
                }
                return mentioned.stream().map(relations::get).filter(Objects::nonNull).map(relation -> findColumn(relation.getName(), name)).filter(Objects::nonNull).toList();
            }

            @Override
            public boolean isBoolean(Column column) {
                return column.getType() != null && types.read(column.getType()).kind() == PortableTypes.Kind.BOOLEAN;
            }

            @Override
            public boolean isCharacter(Column column) {
                return column.getType() != null && types.read(column.getType()).isCharacter();
            }

            @Override
            public boolean isOwnSchema(String name) {
                return relations.values().stream().map(Relation::getSchema).filter(Objects::nonNull)
                        .anyMatch(schema -> name.equalsIgnoreCase(schema.getName()) || name.equalsIgnoreCase(schema.getCatalogName()));
            }
        }
    }
}
