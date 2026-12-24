package liquibase.diff.output.changelog.portable;

import liquibase.Scope;
import liquibase.change.Change;
import liquibase.change.ColumnConfig;
import liquibase.change.core.InsertDataChange;
import liquibase.changelog.ChangeSet;
import liquibase.changeset.ChangeSetServiceFactory;
import liquibase.database.Database;
import liquibase.database.ObjectQuotingStrategy;
import liquibase.database.core.AbstractPostgresDatabase;
import liquibase.database.core.MSSQLDatabase;
import liquibase.database.jvm.JdbcConnection;
import liquibase.exception.DatabaseException;
import liquibase.exception.UnexpectedLiquibaseException;
import liquibase.precondition.Precondition;
import liquibase.precondition.core.ChangeLogPropertyDefinedPrecondition;
import liquibase.precondition.core.PreconditionContainer;
import liquibase.statement.DatabaseFunction;
import liquibase.structure.core.Column;
import liquibase.structure.core.StoredDatabaseLogic;
import liquibase.structure.core.Table;

import java.math.BigDecimal;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.*;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import static liquibase.diff.output.changelog.portable.TenantTable.lower;

/**
 * Turns the rows of one tenant into rows for any tenant, which is a parameter of the changelog.
 * <p>
 * Every row gets a new UUID that is worked out from the tenant and the UUID that it had. So references between the rows
 * stay right without looking anything up, and a tenant gets the same ones each time. Numbers that the database assigns are
 * left to it. What refers to a row of all tenants stays as it is.
 */
public class TenantRows {

    static final String KEYS_ATTRIBUTE = "changelogTenantKeys";
    /** Leaves room for the prefix with the tenant, which can be a UUID. */
    static final int MAX_ID_LENGTH = 150;

    /** Functions of PostgreSQL take 100 at most. */
    private static final int MAX_ARGUMENTS = 60;

    /** Columns that say who did something. */
    private static final Pattern AUDIT = Pattern.compile("(?i)^(?:created|modified|updated|changed|inserted)|(?:_by|[a-z]By)$");

    private static final Pattern UUID = Pattern.compile("(?i)[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}");

    /**
     * @param columns  the sets of columns that each identify the row
     * @param idValues what to name the changeset after, or null if that is all of the row
     */
    record Keys(List<List<String>> columns, List<String> idValues) {
    }

    private final Database source;
    private final List<Database> databases;
    private final ChangelogProperties properties;
    private final String tenant;
    private final String tenantColumn;
    private final String parameter;
    private final Map<String, TenantTable> tables = new LinkedHashMap<>();
    private final Map<Table, TableMetadata> metadata = new HashMap<>();
    /** The table that has one row for each tenant, or null if it isn't known. */
    private TenantTable tenants;
    /** The column of that table which the tenant columns of the others refer to. */
    private String tenantsKey;
    /** The column of that table that has a UUID, for every UUID of the tenant. */
    private final Map<String, String> tenantUuids = new LinkedHashMap<>();
    private List<Row> rows = new ArrayList<>();
    /** The UUIDs that are replaced. */
    private Set<String> replaced = Set.of();
    private Map<String, Row> byReference = Map.of();
    private TriggerEffects effects;
    private PreconditionContainer preconditions;

    public TenantRows(ChangelogOutputOptions options, Database source, List<Database> databases, ChangelogProperties properties) {
        this.source = source;
        this.databases = databases;
        this.properties = properties;
        this.tenant = options.getTenantId();
        this.tenantColumn = options.getTenantColumn();
        this.parameter = parameter(options);
    }

    static String parameter(ChangelogOutputOptions options) {
        return "${" + lower(options.getTenantColumn()) + "}";
    }

    /**
     * @return what has to be true to run the changelog
     */
    public PreconditionContainer getPreconditions() {
        return preconditions;
    }

    /**
     * @param changeSets one for each table, with a change for each row
     * @param exported   all tables that rows are exported of
     * @param logic      the triggers and routines of the database, which react to new rows
     * @return the ones for any tenant, in an order that foreign keys allow
     */
    public List<ChangeSet> process(List<ChangeSet> changeSets, Collection<Table> exported, Collection<? extends StoredDatabaseLogic<?>> logic) {
        exported.forEach(this::table);
        for (ChangeSet changeSet : changeSets) {
            for (Change change : changeSet.getChanges()) {
                if (change instanceof InsertDataChange insert) {
                    rows.add(new Row(table(insert.get(ChangeSetPostProcessor.SOURCE_TABLE_ATTRIBUTE, Table.class)), insert, changeSet));
                }
            }
        }
        if (tables.values().stream().allMatch(table -> table.getTenantColumn() == null)) {
            throw new UnexpectedLiquibaseException("No table has a column " + tenantColumn + ". Name the one that says which tenant a row is of with --tenant-column");
        }
        findUndeclaredKeys();
        effects = new TriggerEffects(logic, tables.keySet(), source);
        findTenants();
        rows.removeIf(row -> row.table == tenants);
        chooseRows();
        if (rows.isEmpty()) {
            throw new UnexpectedLiquibaseException("Tenant " + tenant + " has no rows that can be used for other tenants");
        }
        reportTables();
        reportOutsideReferences();

        List<ObjectQuotingStrategy> strategies = databases.stream().map(Database::getObjectQuotingStrategy).toList();
        try {
            // names have to be quoted as they are when the changesets run
            ObjectQuotingStrategy strategy = rows.get(0).original.getObjectQuotingStrategy();
            databases.forEach(database -> database.setObjectQuotingStrategy(strategy == null ? ObjectQuotingStrategy.LEGACY : strategy));
            List<Row> sorted = sort();
            rows.forEach(this::findKeys);
            sorted.forEach(this::rewrite);
            sorted.forEach(Row::replaceColumns);
            writePreconditions();
            return toChangeSets(sorted);
        } finally {
            for (int i = 0; i < databases.size(); i++) {
                databases.get(i).setObjectQuotingStrategy(strategies.get(i));
            }
        }
    }

    /**
     * A column that is the id of most tables that have it, such as "uuid", is so in the others too.
     */
    private void findUndeclaredKeys() {
        Map<TenantTable, List<Row>> byTable = rows.stream().collect(Collectors.groupingBy(row -> row.table));
        byTable.forEach((table, itsRows) -> {
            for (String column : table.getColumns()) {
                List<TenantTable> having = tables.values().stream().filter(other -> other.hasColumn(column)).toList();
                long asKey = having.stream().filter(other -> other.hasKey(column)).count();
                boolean isId = asKey > 1 && asKey * 2 > having.size();
                if (isId && itsRows.stream().map(row -> row.value(column)).allMatch(value -> value != null && UUID.matcher(value).matches())
                        && itsRows.stream().map(row -> row.value(column)).distinct().count() == itsRows.size()) {
                    table.addKey(itsRows.get(0).insert.getColumns().stream().map(ColumnConfig::getName).filter(column::equalsIgnoreCase).findFirst().orElse(column));
                }
            }
        });
    }

    private TenantTable table(Table table) {
        return tables.computeIfAbsent(lower(table.getName()), name -> TenantTable.read(table, source, tenantColumn));
    }

    private TableMetadata metadata(TenantTable table) {
        return metadata.computeIfAbsent(table.getTable(), key -> TableMetadata.read(key, source));
    }

    /**
     * Finds the table of tenants: the one that the tenant columns refer to, or else the one that they are the key of.
     */
    private void findTenants() {
        Map<String, Integer> referenced = new TreeMap<>();
        for (TenantTable table : tables.values()) {
            for (TenantTable.Reference reference : table.getReferences()) {
                if (reference.columns().size() == 1 && reference.columns().get(0).equalsIgnoreCase(table.getTenantColumn())) {
                    referenced.merge(reference.table() + " " + reference.referencedColumns().get(0), 1, Integer::sum);
                }
            }
        }
        String most = referenced.entrySet().stream().max(Map.Entry.comparingByValue()).map(Map.Entry::getKey).orElse(null);
        if (most != null) {
            tenantsKey = most.substring(most.lastIndexOf(' ') + 1);
            String name = most.substring(0, most.lastIndexOf(' '));
            Table sibling = tables.values().iterator().next().getTable();
            tenants = tables.containsKey(name) ? tables.get(name) : TenantTable.read(new Table(sibling.getSchema().getCatalogName(), sibling.getSchema().getName(), name), source, tenantColumn);
        } else {
            tenants = tables.values().stream().filter(table -> table.getTenantColumn() != null
                    && (table.getTenantColumn().equals(table.getIdentityColumn()) || table.getPrimaryKey().equals(List.of(table.getTenantColumn()))))
                    .min(Comparator.comparing(table -> !table.getTenantColumn().equals(table.getIdentityColumn()))).orElse(null);
            tenantsKey = tenants == null ? null : tenants.getTenantColumn();
        }
        if (tenants == null) {
            say("WARNING: No table of tenants was found, so the changelog doesn't check whether the tenant exists");
            return;
        }
        List<Map<String, String>> found = query("SELECT * FROM " + name(source, tenants) + " WHERE " + source.escapeObjectName(tenantsKey, Column.class) + " = '" + tenant + "'");
        if (found.isEmpty()) {
            throw new UnexpectedLiquibaseException("There is no tenant " + tenant + " in " + tenants.getName());
        }
        for (List<String> key : tenants.getKeys()) {
            String value = key.size() == 1 ? found.get(0).get(lower(key.get(0))) : null;
            if (value != null && UUID.matcher(value).matches() && !value.equalsIgnoreCase(tenant)) {
                tenantUuids.put(lower(value), key.get(0));
            }
        }
    }

    private List<Map<String, String>> query(String sql) {
        try (Statement statement = ((JdbcConnection) source.getConnection()).createStatement(); ResultSet rs = statement.executeQuery(sql)) {
            List<Map<String, String>> result = new ArrayList<>();
            while (rs.next()) {
                Map<String, String> row = new HashMap<>();
                for (int i = 1; i <= rs.getMetaData().getColumnCount(); i++) {
                    row.put(lower(rs.getMetaData().getColumnName(i)), rs.getString(i));
                }
                result.add(row);
            }
            return result;
        } catch (SQLException | DatabaseException e) {
            throw new UnexpectedLiquibaseException("Cannot read the rows of tenant " + tenant + ": " + e.getMessage(), e);
        }
    }

    /**
     * Keeps the rows that are of the tenant, by themselves or through what they refer to, and that can exist once for each tenant.
     */
    private void chooseRows() {
        List<Row> dependent = new ArrayList<>(rows.stream().filter(row -> row.table.getTenantColumn() == null).toList());
        rows = new ArrayList<>(rows.stream().filter(row -> row.table.getTenantColumn() != null).toList());
        boolean grows = true;
        while (grows) {
            index();
            List<Row> found = dependent.stream().filter(this::refersToRow).toList();
            rows.addAll(found);
            dependent.removeAll(new HashSet<>(found));
            grows = !found.isEmpty();
        }
        Map<String, Integer> unrepeatable = new TreeMap<>();
        boolean shrinks = true;
        while (shrinks) {
            index();
            List<Row> kept = new ArrayList<>();
            for (Row row : rows) {
                List<String> key = row.table.getKeys().stream().filter(columns -> !isRepeatable(row, columns)).findFirst().orElse(null);
                if (key != null) {
                    unrepeatable.merge(row.table.getName() + " (" + String.join(", ", key) + ")", 1, Integer::sum);
                } else if (row.table.getTenantColumn() != null || refersToRow(row)) {
                    kept.add(row);
                }
            }
            shrinks = kept.size() < rows.size();
            rows = kept;
        }
        if (!unrepeatable.isEmpty()) {
            say("WARNING: Left out, because these columns can't have the same value for another tenant: "
                    + unrepeatable.entrySet().stream().map(entry -> count(entry.getValue()) + " of " + entry.getKey()).collect(Collectors.joining(", ")));
        }
    }

    private void index() {
        replaced = new HashSet<>();
        byReference = new HashMap<>();
        Set<List<String>> referenced = new HashSet<>();
        tables.values().forEach(table -> table.getReferences().forEach(reference -> {
            List<String> columns = new ArrayList<>(List.of(reference.table()));
            reference.referencedColumns().forEach(column -> columns.add(lower(column)));
            referenced.add(columns);
        }));
        for (Row row : rows) {
            row.table.getKeys().stream().filter(key -> key.size() == 1).map(key -> row.value(key.get(0)))
                    .filter(value -> value != null && UUID.matcher(value).matches()).forEach(replaced::add);
            for (List<String> columns : referenced) {
                if (columns.get(0).equals(lower(row.table.getName()))) {
                    String key = referenceKey(columns.get(0), columns.subList(1, columns.size()), columns.subList(1, columns.size()), row);
                    if (key != null) {
                        byReference.put(key, row);
                    }
                }
            }
        }
        // the UUID of a row can be the one of a row that all tenants share, and then stays that
        for (Row row : rows) {
            for (TenantTable.Reference reference : row.table.getReferences()) {
                if (reference.columns().size() == 1 && !reference.table().equals(lower(row.table.getName())) && referencedRow(row, reference) == null) {
                    String value = row.value(reference.columns().get(0));
                    if (value != null) {
                        replaced.remove(value);
                    }
                }
            }
        }
    }

    private static String referenceKey(String table, List<String> referencedColumns, List<String> columns, Row row) {
        TreeMap<String, String> values = new TreeMap<>();
        for (int i = 0; i < columns.size(); i++) {
            String value = row.value(columns.get(i));
            if (value == null) {
                return null;
            }
            values.put(lower(referencedColumns.get(i)), value);
        }
        return table + " " + values;
    }

    /**
     * @return the row that this one refers to, or null if that isn't exported
     */
    private Row referencedRow(Row row, TenantTable.Reference reference) {
        String key = referenceKey(reference.table(), reference.referencedColumns(), reference.columns(), row);
        return key == null ? null : byReference.get(key);
    }

    private boolean refersToRow(Row row) {
        return row.table.getReferences().stream().map(reference -> referencedRow(row, reference)).anyMatch(other -> other != null && other != row);
    }

    private boolean isRepeatable(Row row, List<String> key) {
        return key.stream().anyMatch(column -> row.value(column) == null || isDifferentForEachTenant(row, column));
    }

    private boolean isDifferentForEachTenant(Row row, String column) {
        return column.equalsIgnoreCase(row.table.getTenantColumn()) || column.equalsIgnoreCase(row.table.getIdentityColumn())
                || isReplaced(row.value(column)) || refersToTenant(row, column) || referencedIdentity(row, column) != null;
    }

    private boolean isReplaced(String value) {
        return value != null && (replaced.contains(value) || tenantUuids.containsKey(value));
    }

    private boolean refersToTenant(Row row, String column) {
        return tenants != null && row.table.getReferences().stream().anyMatch(reference -> reference.table().equals(lower(tenants.getName()))
                && reference.columns().size() == 1 && reference.columns().get(0).equalsIgnoreCase(column) && reference.referencedColumns().get(0).equalsIgnoreCase(tenantsKey))
                && lower(tenant).equals(row.value(column));
    }

    /**
     * @return the row whose number, assigned by the database, is in this column
     */
    private Row referencedIdentity(Row row, String column) {
        for (TenantTable.Reference reference : row.table.getReferences()) {
            for (int i = 0; i < reference.columns().size(); i++) {
                if (reference.columns().get(i).equalsIgnoreCase(column)) {
                    Row other = referencedRow(row, reference);
                    if (other != null && reference.referencedColumns().get(i).equalsIgnoreCase(other.table.getIdentityColumn())) {
                        return other;
                    }
                }
            }
        }
        return null;
    }

    /**
     * Puts rows after the ones they refer to, and otherwise keeps the rows of a table together.
     */
    private List<Row> sort() {
        Map<TenantTable, List<Row>> byTable = new LinkedHashMap<>();
        rows.stream().sorted(Comparator.comparing(row -> lower(row.table.getName()))).forEach(row -> byTable.computeIfAbsent(row.table, table -> new ArrayList<>()).add(row));
        Set<TenantTable> visited = new LinkedHashSet<>();
        byTable.keySet().forEach(table -> visit(table, byTable.keySet(), visited, new HashSet<>()));
        Set<Row> sorted = new LinkedHashSet<>();
        visited.forEach(table -> byTable.get(table).forEach(row -> visit(row, sorted)));
        return new ArrayList<>(sorted);
    }

    private void visit(TenantTable table, Set<TenantTable> all, Set<TenantTable> visited, Set<TenantTable> path) {
        if (!visited.contains(table) && path.add(table)) {
            table.getReferences().stream().map(reference -> tables.get(reference.table())).filter(all::contains).forEach(other -> visit(other, all, visited, path));
            // these matter less, because nothing says that they are always right
            effects.neededFirst(lower(table.getName())).stream().map(tables::get).filter(all::contains).forEach(other -> visit(other, all, visited, path));
            visited.add(table);
        }
    }

    /** Goes through chains of any length, so it doesn't call itself. */
    private void visit(Row first, Set<Row> sorted) {
        Deque<Row> stack = new ArrayDeque<>(List.of(first));
        Set<Row> path = new LinkedHashSet<>();
        while (!stack.isEmpty()) {
            Row row = stack.peek();
            if (sorted.contains(row)) {
                stack.pop();
                continue;
            }
            path.add(row);
            List<Row> before = row.table.getReferences().stream().map(reference -> referencedRow(row, reference))
                    .filter(other -> other != null && other != row && !sorted.contains(other)).toList();
            if (before.isEmpty()) {
                sorted.add(row);
                path.remove(row);
                stack.pop();
                continue;
            }
            if (before.stream().anyMatch(path::contains)) {
                throw new UnexpectedLiquibaseException("Rows of " + path.stream().map(other -> other.table.getName()).distinct().collect(Collectors.joining(" and "))
                        + " refer to each other in a circle, so none can be added first. Leave a table out with --exclude-objects=table:<name>");
            }
            before.forEach(stack::push);
        }
    }

    /**
     * Finds what tells whether the row is there already, while it still has its own values.
     */
    private void findKeys(Row row) {
        Set<String> incomparable = metadata(row.table).getIncomparableColumns();
        List<List<String>> usable = row.table.getKeys().stream().filter(key -> !RowGuard.containsIgnoreCase(key, String.valueOf(row.table.getIdentityColumn()))
                && key.stream().allMatch(column -> row.value(column) != null && !RowGuard.containsIgnoreCase(incomparable, column))).toList();
        List<String> content = effects.isFilledByTrigger(lower(row.table.getName())) ? contentOf(row) : List.of();
        if (usable.isEmpty()) {
            // only the same row can be told apart from the others then
            List<String> all = row.insert.getColumns().stream().map(ColumnConfig::getName).filter(column -> !column.equalsIgnoreCase(row.table.getIdentityColumn())
                    && !RowGuard.containsIgnoreCase(incomparable, column) && !RowGuard.containsIgnoreCase(metadata(row.table).getGeneratedColumns(), column)).toList();
            row.keys = new Keys(content.isEmpty() ? List.of(all) : List.of(all, content), null);
            return;
        }
        // names are easier to recognise than a UUID
        List<String> idValues = null;
        for (List<String> key : usable) {
            List<String> others = key.stream().filter(column -> !column.equalsIgnoreCase(row.table.getTenantColumn())).toList();
            boolean readable = others.size() < key.size() && others.stream().noneMatch(column -> isDifferentForEachTenant(row, column) || UUID.matcher(row.value(column)).matches());
            if (readable) {
                idValues = others.stream().map(row::value).toList();
                break;
            }
        }
        List<List<String>> all = new ArrayList<>(usable);
        if (!content.isEmpty()) {
            all.add(content);
        }
        row.keys = new Keys(all, idValues != null ? idValues : usable.get(0).stream().filter(column -> !column.equalsIgnoreCase(row.table.getTenantColumn())).map(row::value).toList());
    }

    /**
     * A row that a trigger added already has a UUID of its own, but is about the same other rows.
     */
    private List<String> contentOf(Row row) {
        List<String> related = row.insert.getColumns().stream().map(ColumnConfig::getName).filter(column -> row.value(column) != null && !row.table.hasKey(column)
                && !AUDIT.matcher(column).find() && !column.equalsIgnoreCase(row.table.getTenantColumn())
                && (UUID.matcher(row.value(column)).matches() || referencedIdentity(row, column) != null)).toList();
        if (related.stream().noneMatch(column -> isDifferentForEachTenant(row, column))) {
            return List.of(); // rows about something else would look the same
        }
        if (row.table.getTenantColumn() == null) {
            return related;
        }
        List<String> result = new ArrayList<>(List.of(row.table.getTenantColumn()));
        result.addAll(related);
        return result;
    }

    private void rewrite(Row row) {
        List<ColumnConfig> result = new ArrayList<>();
        for (ColumnConfig original : row.insert.getColumns()) {
            String name = original.getName();
            String value = row.value(name);
            if (name.equalsIgnoreCase(row.table.getIdentityColumn())) {
                continue;
            }
            Row numbered = value == null ? null : referencedIdentity(row, name);
            if (value == null) {
                result.add(original);
            } else if (name.equalsIgnoreCase(row.table.getTenantColumn()) || refersToTenant(row, name)) {
                boolean number = original.getValue() == null;
                ColumnConfig column = new ColumnConfig().setName(name);
                result.add(number ? column.setValueComputed(new DatabaseFunction(parameter)) : column.setValue(parameter));
            } else if (tenantUuids.containsKey(value)) {
                result.add(computed(name, tenantValue(tenantUuids.get(value))));
            } else if (replaced.contains(value)) {
                result.add(computed(name, newUuid(value, row.table.isUuid(name))));
            } else if (numbered != null) {
                result.add(computed(name, findNumber(numbered, row.table)));
            } else {
                String text = replaceInText(row, original);
                result.add(text == null ? original : computed(name, text));
            }
        }
        row.rewritten = result;
    }

    private static ColumnConfig computed(String name, String sql) {
        return new ColumnConfig().setName(name).setValueComputed(new DatabaseFunction(sql));
    }

    /**
     * @param typed whether it is for a column of a type for UUIDs
     */
    private String newUuid(String original, boolean typed) {
        // the SQL is long, so it is only written once
        String suffix = typed ? "" : "_text";
        return define("new_uuid" + suffix, database -> uuidSql(database, typed)[0]) + "'" + parameter + ":" + original + "'" + define("new_uuid" + suffix + "_end", database -> uuidSql(database, typed)[1]);
    }

    /**
     * Makes a UUID out of the MD5 hash of a text, which every database works out in the same way. Marks it as one of version
     * 3, because some programs refuse UUIDs without a version.
     *
     * @return what comes before the text, and what comes after it
     */
    private static String[] uuidSql(Database database, boolean typed) {
        if (database instanceof MSSQLDatabase) {
            return new String[]{(typed ? "CAST(" : "LOWER(") + "STUFF(STUFF(STUFF(STUFF(CONVERT(char(32), HASHBYTES('MD5', ",
                    "), 2), 21, 0, '-'), 17, 1, '-8'), 13, 1, '-3'), 9, 0, '-')" + (typed ? " AS uniqueidentifier)" : ")")};
        }
        if (database instanceof AbstractPostgresDatabase) {
            return new String[]{(typed ? "CAST(" : "") + "OVERLAY(OVERLAY(OVERLAY(OVERLAY(MD5(",
                    ") PLACING '-' FROM 21 FOR 0) PLACING '-8' FROM 17 FOR 1) PLACING '-3' FROM 13 FOR 1) PLACING '-' FROM 9 FOR 0)" + (typed ? " AS uuid)" : "")};
        }
        return new String[]{"INSERT(INSERT(INSERT(INSERT(MD5(", "), 21, 0, '-'), 17, 1, '-8'), 13, 1, '-3'), 9, 0, '-')"};
    }

    private String define(String name, Function<Database, String> value) {
        Map<Database, String> values = new LinkedHashMap<>();
        databases.forEach(database -> values.put(database, value.apply(database)));
        return properties.define(name, values);
    }

    /**
     * @return the SQL if it is the same on every database, else a property that has it
     */
    private String shared(String name, Function<Database, String> sql) {
        List<String> different = databases.stream().map(sql).distinct().toList();
        return different.size() == 1 ? different.get(0) : define(name, sql);
    }

    private String tenantValue(String column) {
        return shared("tenant_" + column, database -> "(SELECT " + database.escapeObjectName(column, Column.class) + " FROM " + name(database, tenants)
                + " WHERE " + database.escapeObjectName(tenantsKey, Column.class) + " = " + tenantLiteral() + ")");
    }

    private String tenantLiteral() {
        TenantTable any = tables.values().stream().filter(table -> table.getTenantColumn() != null).findFirst().orElseThrow();
        return any.isNumericTenant() ? parameter : "'" + parameter + "'";
    }

    /**
     * Finds the number that the database gave to a row that was added before.
     */
    private String findNumber(Row row, TenantTable forTable) {
        String column = row.table.getIdentityColumn();
        return shared("id_of_" + row.table.getName(), database -> {
            String id = database.escapeObjectName(column, Column.class);
            String where = row.keys.columns().get(0).stream().map(key -> {
                String literal = RowGuard.literal(row.rewritten(key).getValueObject(), database);
                return database.escapeObjectName(key, Column.class) + ("NULL".equals(literal) ? " IS NULL" : " = " + literal);
            }).collect(Collectors.joining(" AND "));
            String find = "SELECT MAX(" + id + ") AS " + id + " FROM " + name(database, row.table) + " WHERE " + where;
            // MySQL doesn't read directly from the table that it adds to
            return row.table == forTable ? "(SELECT " + id + " FROM (" + find + ") found)" : "(" + find + ")";
        });
    }

    private static String name(Database database, TenantTable table) {
        return database.escapeObjectName(table.getName(), Table.class);
    }

    private void writePreconditions() {
        preconditions = new PreconditionContainer();
        preconditions.setOnFail(PreconditionContainer.FailOption.HALT);
        preconditions.setOnError(PreconditionContainer.ErrorOption.HALT);
        ChangeLogPropertyDefinedPrecondition defined = new ChangeLogPropertyDefinedPrecondition();
        defined.setProperty(lower(tenantColumn));
        preconditions.addNestedPrecondition(defined);
        if (tenants != null) {
            // Its own rows have other UUIDs, so they would all be added again
            String notSource = tenantUuids.isEmpty() ? "" : tenantUuids.entrySet().iterator().next().getValue();
            String sourceUuid = tenantUuids.isEmpty() ? "" : tenantUuids.keySet().iterator().next();
            for (Precondition check : new ChangeSetGuardFactory(databases, false).sqlCheck("1", database -> "SELECT COUNT(*) FROM " + name(database, tenants) + " WHERE "
                    + database.escapeObjectName(tenantsKey, Column.class) + " = " + tenantLiteral()
                    + (notSource.isEmpty() ? "" : " AND " + database.escapeObjectName(notSource, Column.class) + " <> '" + sourceUuid + "'")).getNestedPreconditions()) {
                preconditions.addNestedPrecondition(check);
            }
            preconditions.setOnFailMessage("Pass the tenant to set up, for example -D" + lower(tenantColumn) + "=42. It has to be in " + tenants.getName()
                    + (notSource.isEmpty() ? "" : ", and can't be the one that this changelog was made from"));
        }
    }

    private static List<ChangeSet> toChangeSets(List<Row> sorted) {
        List<ChangeSet> result = new ArrayList<>();
        Row previous = null;
        for (Row row : sorted) {
            if (previous == null || previous.table != row.table) {
                ChangeSet original = row.original;
                String context = original.getContextFilter() == null || original.getContextFilter().isEmpty() ? null : original.getContextFilter().getOriginalString();
                ChangeSet changeSet = ChangeSetServiceFactory.getInstance().createChangeSetService().createChangeSet(original.getId(), original.getAuthor(), original.isAlwaysRun(),
                        original.isRunOnChange(), original.getFilePath(), context, null, null, null, original.isRunInTransaction(), original.getObjectQuotingStrategy(), null);
                changeSet.setCreated(original.getCreated());
                changeSet.setLabels(original.getLabels());
                result.add(changeSet);
            }
            result.get(result.size() - 1).addChange(row.insert);
            previous = row;
        }
        return result;
    }

    private void reportTables() {
        String shared = tables.values().stream().filter(table -> table != tenants && table.getTenantColumn() == null && rows.stream().noneMatch(row -> row.table == table))
                .map(TenantTable::getName).sorted().collect(Collectors.joining(", "));
        if (!shared.isEmpty()) {
            say("Left out, because their rows are not of one tenant: " + shared);
        }
    }

    /**
     * Another tenant would use the rows of this one.
     */
    private void reportOutsideReferences() {
        Map<String, Set<String>> ofTenant = new HashMap<>();
        Map<String, Set<String>> found = new TreeMap<>();
        for (Row row : rows) {
            for (TenantTable.Reference reference : row.table.getReferences()) {
                String value = reference.columns().size() == 1 ? row.value(reference.columns().get(0)) : null;
                if (value == null || (tenants != null && reference.table().equals(lower(tenants.getName()))) || referencedRow(row, reference) != null) {
                    continue;
                }
                String column = reference.referencedColumns().get(0);
                Set<String> values = ofTenant.computeIfAbsent(reference.table() + " " + column, key -> {
                    Table other = new Table(row.table.getTable().getSchema().getCatalogName(), row.table.getTable().getSchema().getName(), reference.table());
                    TenantTable table = tables.computeIfAbsent(reference.table(), name -> TenantTable.read(other, source, tenantColumn));
                    return table.getTenantColumn() == null ? Set.of() : query("SELECT " + source.escapeObjectName(column, Column.class) + " FROM " + name(source, table)
                            + table.rowsOf(tenant, source)).stream().map(result -> normalize(result.get(lower(column)))).collect(Collectors.toSet());
                });
                if (values.contains(value)) {
                    found.computeIfAbsent(reference.table(), key -> new TreeSet<>()).add(row.table.getName() + "." + reference.columns().get(0));
                }
            }
        }
        if (!found.isEmpty()) {
            say("WARNING: Still refer to rows of tenant " + tenant + ", which aren't in the changelog: "
                    + found.entrySet().stream().map(entry -> String.join(", ", entry.getValue()) + " to " + entry.getKey()).collect(Collectors.joining("; ")));
        }
    }

    /**
     * @return SQL for the text with the new UUIDs of the rows that it mentions, or null if it mentions none
     */
    private String replaceInText(Row row, ColumnConfig column) {
        String value = column.getValue();
        if (value == null || value.length() <= 36) {
            return null;
        }
        List<String> parts = new ArrayList<>();
        Matcher uuid = UUID.matcher(value);
        int end = 0;
        while (uuid.find()) {
            String original = lower(uuid.group());
            if (isReplaced(original)) {
                addText(parts, value.substring(end, uuid.start()));
                String replacement = tenantUuids.containsKey(original) ? tenantValue(tenantUuids.get(original)) : newUuid(original, false);
                boolean upperCase = !uuid.group().equals(original) && uuid.group().equals(original.toUpperCase(Locale.ROOT));
                parts.add(upperCase ? "UPPER(" + replacement + ")" : replacement);
                end = uuid.end();
            }
        }
        if (parts.isEmpty()) {
            return null;
        }
        addText(parts, value.substring(end));
        String joined = concat(parts);
        return row.table.isJson(column.getName()) ? define("sql_json", database -> database instanceof AbstractPostgresDatabase ? "CAST(" : "CONCAT('', ") + joined
                + define("sql_json_end", database -> database instanceof AbstractPostgresDatabase ? " AS jsonb)" : ")") : joined;
    }

    /** Text between quotes is not read in the same way by every database. */
    private void addText(List<String> parts, String text) {
        String[] pieces = text.split("\\\\", -1);
        for (int i = 0; i < pieces.length; i++) {
            if (i > 0) {
                parts.add(define("sql_backslash", database -> database instanceof MSSQLDatabase ? "N'\\'" : database instanceof AbstractPostgresDatabase ? "text'\\'" : "_utf8mb4'\\\\'"));
            }
            if (!pieces[i].isEmpty()) {
                parts.add(define("sql_text", database -> database instanceof MSSQLDatabase ? "N" : database instanceof AbstractPostgresDatabase ? "text" : "_utf8mb4")
                        + "'" + pieces[i].replace("'", "''") + "'");
            }
        }
    }

    private String concat(List<String> parts) {
        List<String> remaining = parts;
        while (remaining.size() > MAX_ARGUMENTS) {
            List<String> shorter = new ArrayList<>();
            for (int i = 0; i < remaining.size(); i += MAX_ARGUMENTS) {
                shorter.add(concat(remaining.subList(i, Math.min(i + MAX_ARGUMENTS, remaining.size()))));
            }
            remaining = shorter;
        }
        // SQL Server cuts the result off, unless one of the parts can be long
        return define("sql_concat", database -> database instanceof MSSQLDatabase ? "CONCAT(CAST('' AS nvarchar(max)), " : "CONCAT(") + String.join(", ", remaining) + ")";
    }

    private static String count(int rows) {
        return rows == 1 ? "1 row" : rows + " rows";
    }

    private static void say(String message) {
        Scope.getCurrentScope().getUI().sendMessage(message);
    }

    /**
     * @return the value in a form that is the same wherever it is used
     */
    private static String normalize(Object value) {
        if (value == null) {
            return null;
        }
        if (value instanceof Number number) {
            return new BigDecimal(number.toString()).stripTrailingZeros().toPlainString();
        }
        String text = value.toString();
        return UUID.matcher(text).matches() ? lower(text) : text;
    }

    /**
     * One row of the tenant.
     */
    private static class Row {
        private final TenantTable table;
        private final InsertDataChange insert;
        private final ChangeSet original;
        private final Map<String, String> values = new HashMap<>();
        private Keys keys;
        private List<ColumnConfig> rewritten;

        Row(TenantTable table, InsertDataChange insert, ChangeSet original) {
            this.table = table;
            this.insert = insert;
            this.original = original;
            insert.getColumns().forEach(column -> values.put(lower(column.getName()), normalize(column.getValueObject())));
        }

        String value(String column) {
            return values.get(lower(column));
        }

        ColumnConfig rewritten(String column) {
            return rewritten.stream().filter(config -> config.getName().equalsIgnoreCase(column)).findFirst().orElseThrow();
        }

        void replaceColumns() {
            insert.setColumns(rewritten);
            insert.set(KEYS_ATTRIBUTE, keys);
        }
    }
}
