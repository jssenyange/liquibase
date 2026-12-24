package liquibase.diff.output.changelog.portable;

import liquibase.database.Database;
import liquibase.snapshot.jvm.TriggerSnapshotGenerator;
import liquibase.structure.DatabaseObject;
import liquibase.structure.core.*;
import liquibase.util.SqlTokens;

import java.util.*;

/**
 * Puts objects in an order in which they can be created.
 * <p>
 * Objects are created type by type, with data before anything that could reject it or react to it. An object that is
 * needed earlier, such as a function used in the default value of a column, moves up to just before the first object
 * that needs it. What an object needs is read from its source, because no database records it completely.
 */
public class ObjectSorter {

    private static final List<Class<? extends DatabaseObject>> TYPE_ORDER = List.of(Catalog.class, Schema.class, UserDefinedType.class,
            Sequence.class, Table.class, Column.class, PrimaryKey.class, UniqueConstraint.class, Index.class, Data.class, ForeignKey.class,
            Function.class, CheckConstraint.class, View.class, StoredProcedure.class, Trigger.class);

    private final Database database;
    private final List<DatabaseObject> objects;
    private final Map<DatabaseObject, Integer> positions = new IdentityHashMap<>();
    /** For each object, the positions of the objects it needs. Sorted, so that the result is always the same. */
    private final List<SortedSet<Integer>> needs = new ArrayList<>();
    /** Objects that others can refer to, by lower case name. */
    private final Map<String, List<DatabaseObject>> named = new HashMap<>();

    /**
     * @param objects in the order to keep for objects of the same type
     */
    public ObjectSorter(Collection<? extends DatabaseObject> objects, Database database) {
        this.database = database;
        this.objects = new ArrayList<>(objects);
        this.objects.sort(Comparator.comparingInt(ObjectSorter::rank));
    }

    private static int rank(DatabaseObject object) {
        // the columns of a view come with it
        boolean partOfView = object instanceof Column column && column.getRelation() instanceof View;
        int rank = TYPE_ORDER.indexOf(partOfView ? View.class : object.getClass());
        return rank < 0 ? TYPE_ORDER.size() : rank;
    }

    /**
     * @return whether the object is of a type that has to be sorted here
     */
    public static boolean isSchemaLogic(DatabaseObject object) {
        return isSchemaLogic(object.getClass());
    }

    public static boolean isSchemaLogic(Class<? extends DatabaseObject> type) {
        return List.of(UserDefinedType.class, Function.class, CheckConstraint.class, StoredProcedure.class, Trigger.class).contains(type);
    }

    /**
     * @return the objects sorted by type only
     */
    public List<DatabaseObject> sortByType() {
        return objects;
    }

    public List<DatabaseObject> sort() {
        for (DatabaseObject object : objects) {
            positions.put(object, needs.size());
            needs.add(new TreeSet<>());
            addName(object);
        }
        objects.forEach(this::addStructuralNeeds);
        // Tables and views are checked when they are created and functions usually aren't. So if two objects refer to
        // each other, the function is the one that can wait.
        objects.stream().filter(object -> !isRoutine(object)).forEach(this::addMentionedNeeds);
        objects.stream().filter(ObjectSorter::isRoutine).forEach(this::addMentionedNeeds);

        BitSet sorted = new BitSet();
        List<DatabaseObject> result = new ArrayList<>();
        for (int position = 0; position < objects.size(); position++) {
            addWithNeeds(position, sorted, result);
        }
        return result;
    }

    private void addWithNeeds(int first, BitSet sorted, List<DatabaseObject> result) {
        Deque<Integer> path = new ArrayDeque<>();
        Deque<Iterator<Integer>> pending = new ArrayDeque<>();
        enter(first, sorted, path, pending);
        while (!path.isEmpty()) {
            if (pending.element().hasNext()) {
                enter(pending.element().next(), sorted, path, pending);
            } else {
                pending.pop();
                result.add(objects.get(path.pop()));
            }
        }
    }

    private void enter(int position, BitSet sorted, Deque<Integer> path, Deque<Iterator<Integer>> pending) {
        if (!sorted.get(position)) {
            sorted.set(position);
            path.push(position);
            pending.push(needs.get(position).iterator());
        }
    }

    private static boolean isRoutine(DatabaseObject object) {
        return object instanceof Function || object instanceof StoredProcedure;
    }

    private static String routineName(DatabaseObject object) {
        return object instanceof Function function ? function.getFunctionName() : StoredProcedure.getProcedureName(object);
    }

    private void addName(DatabaseObject object) {
        String name;
        if (isRoutine(object)) {
            name = routineName(object);
        } else if (object instanceof Relation || object instanceof Sequence || object instanceof UserDefinedType) {
            name = object.getName();
        } else {
            return;
        }
        named.computeIfAbsent(key(name), key -> new ArrayList<>()).add(object);
    }

    private static String key(String name) {
        return name == null ? "" : name.toLowerCase(Locale.ROOT);
    }

    private void addStructuralNeeds(DatabaseObject object) {
        if (object instanceof Column column) {
            needRelation(object, column.getRelation());
        } else if (object instanceof Index index) {
            needRelation(object, index.getRelation());
        } else if (object instanceof PrimaryKey key) {
            needRelation(object, key.getTable());
        } else if (object instanceof UniqueConstraint constraint) {
            needRelation(object, constraint.getRelation());
        } else if (object instanceof Data data) {
            needRelation(object, data.getTable());
        } else if (object instanceof ForeignKey key) {
            needRelation(object, key.getForeignKeyTable());
            needRelation(object, key.getPrimaryKeyTable());
        } else if (object instanceof CheckConstraint constraint) {
            needRelation(object, constraint.getTableName(), constraint.getSchema());
        } else if (object instanceof Trigger trigger) {
            needRelation(object, trigger.getTableName(), trigger.getSchema());
            needEarlierTriggers(trigger);
        }
    }

    /**
     * MySQL fires triggers for the same event in the order they were created.
     */
    private void needEarlierTriggers(Trigger trigger) {
        Integer order = trigger.getAttribute(TriggerSnapshotGenerator.FIRING_ORDER, Integer.class);
        if (order == null || order < 2) {
            return;
        }
        for (DatabaseObject other : objects) {
            if (other instanceof Trigger earlier && Objects.equals(earlier.getTableName(), trigger.getTableName())
                    && Objects.equals(earlier.getAttribute(TriggerSnapshotGenerator.FIRES_ON, String.class), trigger.getAttribute(TriggerSnapshotGenerator.FIRES_ON, String.class))
                    && earlier.getAttribute(TriggerSnapshotGenerator.FIRING_ORDER, 0) < order) {
                need(trigger, earlier);
            }
        }
    }

    private void needRelation(DatabaseObject object, Relation relation) {
        if (relation != null) {
            needRelation(object, relation.getName(), relation.getSchema());
        }
    }

    private void needRelation(DatabaseObject object, String name, Schema schema) {
        for (DatabaseObject candidate : named.getOrDefault(key(name), List.of())) {
            if (candidate instanceof Relation && (schema == null || candidate.getSchema() == null
                    || Objects.equals(key(schema.getName()), key(candidate.getSchema().getName())))) {
                need(object, candidate);
            }
        }
    }

    private void addMentionedNeeds(DatabaseObject object) {
        for (String source : sources(object)) {
            List<SqlTokens.Token> tokens = SqlTokens.of(source, database);
            boolean ownNameSeen = !isRoutine(object);
            for (int i = 0; i < tokens.size(); i++) {
                if (!tokens.get(i).isName()) {
                    continue;
                }
                if (!ownNameSeen && tokens.get(i).text().equalsIgnoreCase(routineName(object))) {
                    // where it is declared, which doesn't mean that it needs others with the same name
                    ownNameSeen = true;
                    continue;
                }
                boolean called = i + 1 < tokens.size() && tokens.get(i + 1).isSymbol('(');
                for (DatabaseObject mentioned : named.getOrDefault(key(tokens.get(i).text()), List.of())) {
                    // a function has to be called, otherwise the name is that of a column or something else
                    if (called || !(mentioned instanceof Function)) {
                        need(object, mentioned);
                    }
                }
            }
        }
    }

    private static List<String> sources(DatabaseObject object) {
        List<String> sources = new ArrayList<>();
        if (object instanceof StoredDatabaseLogic<?> logic) {
            sources.add(logic.getBody());
        } else if (object instanceof CheckConstraint constraint) {
            sources.add(constraint.getBody());
        } else if (object instanceof View view) {
            sources.add(view.getDefinition());
        } else if (object instanceof Table table) {
            table.getColumns().forEach(column -> addColumnSources(column, sources));
        } else if (object instanceof Column column) {
            addColumnSources(column, sources);
        } else if (object instanceof Index index) {
            index.getColumns().stream().filter(column -> Boolean.TRUE.equals(column.getComputed())).forEach(column -> sources.add(column.getName()));
        }
        sources.removeIf(Objects::isNull);
        return sources;
    }

    private static void addColumnSources(Column column, List<String> sources) {
        if (column.getDefaultValue() != null) {
            sources.add(column.getDefaultValue().toString());
        }
        if (column.getType() != null) {
            sources.add(column.getType().toString());
        }
    }

    private void need(DatabaseObject object, DatabaseObject needed) {
        int from = positions.get(object);
        int to = positions.get(needed);
        if (from != to && !needs.get(from).contains(to) && !reaches(to, from)) {
            needs.get(from).add(to);
        }
    }

    private boolean reaches(int from, int to) {
        BitSet seen = new BitSet();
        Deque<Integer> pending = new ArrayDeque<>(List.of(from));
        while (!pending.isEmpty()) {
            int next = pending.pop();
            if (next == to) {
                return true;
            }
            if (!seen.get(next)) {
                seen.set(next);
                pending.addAll(needs.get(next));
            }
        }
        return false;
    }
}
