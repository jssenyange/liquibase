package liquibase.diff.output.changelog.portable;

import liquibase.Labels;
import liquibase.Scope;
import liquibase.change.Change;
import liquibase.change.ChangeWithColumns;
import liquibase.change.ColumnConfig;
import liquibase.change.core.CreateProcedureChange;
import liquibase.change.core.CreateViewChange;
import liquibase.change.core.InsertDataChange;
import liquibase.change.core.LoadDataChange;
import liquibase.change.core.RawSQLChange;
import liquibase.change.core.StopChange;
import liquibase.changelog.ChangeSet;
import liquibase.changeset.ChangeSetServiceFactory;
import liquibase.database.Database;
import liquibase.database.ObjectQuotingStrategy;
import liquibase.database.core.AbstractPostgresDatabase;
import liquibase.database.core.MSSQLDatabase;
import liquibase.database.core.MySQLDatabase;
import liquibase.exception.UnexpectedLiquibaseException;
import liquibase.precondition.core.PreconditionContainer;
import liquibase.structure.core.Table;

import java.util.*;
import java.util.stream.Collectors;

/**
 * Turns generated changesets into ones that check whether they are needed, have ids that don't change between runs, and
 * each do one thing, so that a check always covers the whole changeset.
 */
public class ChangeSetPostProcessor {

    /** Attribute holding the {@link Table} a data change was read from. */
    public static final String SOURCE_TABLE_ATTRIBUTE = "changelogSourceTable";
    /** The names of the columns of a row that have a time with a time zone, because the table may not be exported with it. */
    public static final String ZONED_COLUMNS_ATTRIBUTE = "changelogZonedColumns";

    /** Attribute set to true on a change that can't run in a transaction. */
    public static final String NO_TRANSACTION_ATTRIBUTE = "changelogNoTransaction";
    private static final String PLACEHOLDER_ATTRIBUTE = "changelogPlaceholder";

    private final ChangelogOutputOptions options;
    private final Database sourceDatabase;
    private final List<Database> databases;
    private final boolean formattedSql;
    private final ChangeSetGuardFactory guards;
    private final StableIdGenerator ids;
    /** What makes the ids of rows different for each tenant. */
    private final String idPrefix;
    private final Map<String, TableMetadata> tables = new HashMap<>();
    private final TargetDatabasePlanner planner;
    private final ObjectTranslations translations;
    /** What the changesets that can't be converted are for, by id. */
    private final Map<String, WrittenByHand> writtenByHand = new HashMap<>();
    private boolean warnedUnsupported;

    /**
     * @param sourceDatabase the database the objects were read from
     * @param databases      the databases the changelog is for
     */
    public ChangeSetPostProcessor(ChangelogOutputOptions options, Database sourceDatabase, List<Database> databases, boolean formattedSql) {
        this(options, sourceDatabase, databases, formattedSql, null);
    }

    /**
     * @param planner writes the changes for databases of another type than the source, or null if there are none
     */
    public ChangeSetPostProcessor(ChangelogOutputOptions options, Database sourceDatabase, List<Database> databases, boolean formattedSql, TargetDatabasePlanner planner) {
        this(options, sourceDatabase, databases, formattedSql, planner, null);
    }

    /**
     * @param translations writes what the planner can't, or null to leave that to the user
     */
    public ChangeSetPostProcessor(ChangelogOutputOptions options, Database sourceDatabase, List<Database> databases, boolean formattedSql, TargetDatabasePlanner planner,
                                  ObjectTranslations translations) {
        this.idPrefix = options.isForTenant() ? "tenant-" + TenantRows.parameter(options) + "-" : "";
        this.ids = options.isForTenant() ? new StableIdGenerator(TenantRows.MAX_ID_LENGTH) : new StableIdGenerator();
        this.planner = planner;
        this.translations = translations;
        this.options = options;
        this.sourceDatabase = sourceDatabase;
        this.databases = databases;
        this.formattedSql = formattedSql;
        this.guards = new ChangeSetGuardFactory(databases, formattedSql);
    }

    /**
     * @param changeSets one changeset per database object
     * @param changed    whether the objects exist already and are being changed
     */
    public List<ChangeSet> process(List<ChangeSet> changeSets, boolean changed) {
        List<ObjectQuotingStrategy> originalStrategies = databases.stream().map(Database::getObjectQuotingStrategy).toList();
        try {
            List<ChangeSet> result = new ArrayList<>();
            for (ChangeSet original : changeSets) {
                // names in the checks have to be quoted the same way as in the changes they belong to
                ObjectQuotingStrategy strategy = original.getObjectQuotingStrategy();
                databases.forEach(database -> database.setObjectQuotingStrategy(quotingFor(database, strategy)));
                result.addAll(new Splitter(original).split(changed));
            }
            return result;
        } finally {
            for (int i = 0; i < databases.size(); i++) {
                databases.get(i).setObjectQuotingStrategy(originalStrategies.get(i));
            }
        }
    }

    private ObjectQuotingStrategy quotingFor(Database database, ObjectQuotingStrategy strategy) {
        if (formattedSql && database instanceof AbstractPostgresDatabase) {
            // its statements are written with the connected database, which quotes everything
            return ObjectQuotingStrategy.QUOTE_ALL_OBJECTS;
        }
        return strategy == null ? ObjectQuotingStrategy.LEGACY : strategy;
    }

    /**
     * Splits up one changeset.
     */
    private class Splitter {
        private final ChangeSet original;
        private final List<ChangeSet> result = new ArrayList<>();

        Splitter(ChangeSet original) {
            this.original = original;
        }

        List<ChangeSet> split(boolean changed) {
            List<Change> changes = original.getChanges();
            if (!changes.isEmpty() && changes.stream().allMatch(ChangeSetPostProcessor::isData)) {
                addData(changes);
            } else if (mustStayTogether(changes)) {
                ChangeTarget target = changes.stream().map(ChangeTarget::of).filter(Objects::nonNull).findFirst().orElse(null);
                add(target == null ? null : target.as(ChangeTarget.Action.REPLACE), changes);
            } else {
                for (List<Change> group : groupByObject(changes)) {
                    ChangeTarget target = ChangeTarget.of(group.get(0));
                    if (changed && target.getAction() == ChangeTarget.Action.CREATE && isReplacement(group.get(0))) {
                        target = target.as(ChangeTarget.Action.REPLACE);
                    }
                    add(target, group);
                }
            }
            return result;
        }

        private void add(ChangeTarget target, List<Change> changes) {
            if (target == null) {
                throw new UnexpectedLiquibaseException("Cannot tell what the change '" + changes.get(0).getSerializedObjectName()
                        + "' creates, so no check or stable id can be written for it. Use --changeset-guards=false and --stable-ids=false to generate it as is.");
            }
            List<TargetDatabasePlanner.Variant> variants = planner == null
                    ? List.of(new TargetDatabasePlanner.Variant(target, target, databases, changes, true, null)) : planner.plan(target, changes);
            variants.forEach(this::add);
        }

        private void add(TargetDatabasePlanner.Variant variant) {
            ChangeTarget target = variant.target();
            List<Change> changes = variant.changes();
            String id = ids.idFor(variant.idTarget(), changes, variant.onlyVersion() ? null : variant.databases().get(0).getShortName());
            ObjectTranslations.Draft draft = null;
            if (variant.isPlaceholder() && planner != null) {
                draft = translations == null ? null : translations.translate(variant, id);
            }
            ChangeSet changeSet = create(id, limitTo(variant.databases()), draft == null ? changes : draft.changes());
            if (variant.isPlaceholder() && planner != null) {
                String name = planner.sourceSql(variant.idTarget()) == null ? "" : variant.idTarget().getName() == null ? variant.idTarget().getRelationName() : variant.idTarget().getName();
                writtenByHand.put(changeSet.getId(), new WrittenByHand(name, variant.databases().get(0).getShortName(), planner.namesUsedBy(variant.idTarget())));
            }
            if (variant.sourceHash() != null) {
                changeSet.setComments(ExistingChangeSets.SOURCE_HASH + variant.sourceHash() + (draft == null ? "" : " - " + draft.comment()));
            }
            if (draft != null) {
                String labels = original.getLabels() == null || original.getLabels().isEmpty() ? "" : original.getLabels() + ",";
                changeSet.setLabels(new Labels(labels + ObjectTranslations.NEEDS_REVIEW));
            }
            // These are meant to run again over the existing object, which a "does not exist" check would prevent.
            boolean replaces = target.getAction() == ChangeTarget.Action.CREATE
                    && (original.isRunOnChange() || isReplacement(changes.get(0)));
            if (options.isGuards() && !replaces) {
                PreconditionContainer guard = new ChangeSetGuardFactory(variant.databases(), formattedSql).guard(target);
                if (guard != null && variant.isPlaceholder() && draft == null) {
                    guard.setOnSqlOutput(PreconditionContainer.OnSqlOutputOption.TEST);
                }
                if (guard != null || !variant.isPlaceholder()) {
                    guard(changeSet, guard);
                }
            }
        }

        private String limitTo(List<Database> supported) {
            return supported.size() == databases.size() ? null : supported.stream().map(Database::getShortName).collect(Collectors.joining(","));
        }

        private void addData(List<Change> changes) {
            Change first = changes.get(0);
            ChangeTarget target = ChangeTarget.of(first);
            TableMetadata table = metadata(first);
            boolean hasIdentity = table.getIdentityColumn() != null
                    && RowGuard.containsIgnoreCase(columnNames(first), table.getIdentityColumn());

            if (first instanceof LoadDataChange) {
                for (Change change : changes) {
                    ChangeSet changeSet = create(ids.idFor(target, List.of(change)), null, withIdentity(change, target, hasIdentity, databases));
                    if (options.isGuards()) {
                        guard(changeSet, guards.guard(target));
                    }
                }
            } else {
                addRows(changes, target, table, hasIdentity);
            }
            if (hasIdentity) {
                addIdentityPosition(target, table.getIdentityColumn());
            }
        }

        private void addRows(List<Change> changes, ChangeTarget target, TableMetadata table, boolean hasIdentity) {
            List<Row> rows = new ArrayList<>();
            for (Change change : changes) {
                InsertDataChange insert = (InsertDataChange) change;
                insert.getColumns().removeIf(column -> RowGuard.containsIgnoreCase(table.getGeneratedColumns(), column.getName()));
                rows.add(new Row(insert, new RowGuard(insert, table, insert), StableIdGenerator.contentOf(List.of(insert))));
            }
            if (rows.get(0).guard().getKeyValues() == null && !options.isForTenant()) {
                Scope.getCurrentScope().getLog(getClass()).warning("Table " + target.getTableName()
                        + " has no primary key or unique index, so its rows are compared on all their values");
                // the database returns them in no particular order
                rows.sort(Comparator.comparing(Row::content));
            }

            Map<String, Integer> occurrences = new HashMap<>();
            Map<String, Integer> duplicates = new HashMap<>();
            for (Row row : rows) {
                int duplicate = duplicates.merge(row.content(), 1, Integer::sum);
                int occurrence = occurrences.merge(row.guard().getIdentity(), 1, Integer::sum);
                List<TargetDatabasePlanner.Variant> variants = planner == null ? List.of(new TargetDatabasePlanner.Variant(target, target, databases, List.of(row.insert()), true, null))
                        : planner.plan(target, List.of(row.insert()));
                for (TargetDatabasePlanner.Variant variant : variants) {
                    InsertDataChange insert = (InsertDataChange) variant.changes().get(0);
                    String id = idPrefix + ids.idForRow(target, row.guard().getKeyValues(), row.content(), duplicate, variant.onlyVersion() ? null : variant.databases().get(0).getShortName());
                    ChangeSet changeSet = create(id, limitTo(variant.databases()), withIdentity(insert, target, hasIdentity, variant.databases()));
                    if (options.isGuards()) {
                        guard(changeSet, new ChangeSetGuardFactory(variant.databases(), formattedSql).guard(new RowGuard(insert, table, row.insert()), occurrence));
                    }
                }
                if (formattedSql && databases.get(0) instanceof MSSQLDatabase) {
                    RowGuard.protectLineBreaks(row.insert(), databases.get(0));
                }
            }
        }

        /**
         * SQL Server refuses explicit identity values unless asked to accept them, one table at a time.
         */
        private List<Change> withIdentity(Change change, ChangeTarget target, boolean hasIdentity, List<Database> databases) {
            Database mssql = databases.stream().filter(MSSQLDatabase.class::isInstance).findFirst().orElse(null);
            if (!hasIdentity || mssql == null) {
                return List.of(change);
            }
            String table = mssql.escapeTableName(target.getCatalogName(), target.getSchemaName(), target.getTableName());
            return List.of(identityInsert(table, "ON", databases), change, identityInsert(table, "OFF", databases));
        }

        private RawSQLChange identityInsert(String table, String state, List<Database> databases) {
            RawSQLChange change = new RawSQLChange("SET IDENTITY_INSERT " + table + " " + state);
            if (databases.size() > 1) {
                change.setDbms("mssql");
            }
            return change;
        }

        /**
         * PostgreSQL doesn't notice explicit identity values, so without this the next new row would reuse one.
         */
        private void addIdentityPosition(ChangeTarget target, String column) {
            Database postgres = databases.stream().filter(AbstractPostgresDatabase.class::isInstance).findFirst().orElse(null);
            if (postgres == null) {
                return;
            }
            String table = postgres.escapeTableName(target.getCatalogName(), target.getSchemaName(), target.getTableName());
            String max = "(SELECT MAX(" + postgres.escapeColumnName(null, null, null, column) + ") FROM " + table + ")";
            String sequence = "pg_get_serial_sequence(" + CatalogQueries.literal(table) + ", " + CatalogQueries.literal(column) + ")";
            RawSQLChange change = new RawSQLChange("SELECT setval(" + sequence + ", " + max + ")");
            change.setSplitStatements(false);

            ChangeSet changeSet = create(ids.idFor("identity", target, change.getSql()), databases.size() > 1 ? postgres.getShortName() : null, List.of(change));
            if (options.isGuards()) {
                String behind = "SELECT CASE WHEN " + max + " > COALESCE(pg_sequence_last_value(" + sequence + "::regclass), 0) THEN 1 ELSE 0 END";
                guard(changeSet, new ChangeSetGuardFactory(List.of(postgres), formattedSql).sqlCheck("1", database -> behind));
            }
        }

        private ChangeSet create(String stableId, String dbms, List<Change> changes) {
            String id = original.getId();
            if (options.isStableIds()) {
                id = stableId;
            } else if (!result.isEmpty()) {
                id += "-" + (result.size() + 1);
            }
            String context = original.getContextFilter() == null || original.getContextFilter().isEmpty()
                    ? null : original.getContextFilter().getOriginalString();
            ChangeSet changeSet = ChangeSetServiceFactory.getInstance().createChangeSetService().createChangeSet(id, original.getAuthor(),
                    original.isAlwaysRun(), original.isRunOnChange(), original.getFilePath(), context, dbms, null, null,
                    changes.stream().noneMatch(change -> change.get(NO_TRANSACTION_ATTRIBUTE, false)),
                    original.getObjectQuotingStrategy(), null);
            changeSet.setCreated(original.getCreated());
            changeSet.setLabels(original.getLabels());
            changes.stream().map(change -> formattedSql && change instanceof StopChange stop ? raiseError(stop, databases.get(0)) : change)
                    .forEach(changeSet::addChange);
            result.add(changeSet);
            return changeSet;
        }
    }

    /**
     * @return SQL that stops the update, because formatted SQL has no other way to do that
     */
    private static RawSQLChange raiseError(StopChange stop, Database database) {
        String message = stop.getMessage();
        if (database instanceof MySQLDatabase && message.length() > 128) {
            message = message.substring(0, 125) + "...";
        }
        String literal = CatalogQueries.literal(message.replaceAll("\\s+", " "));
        RawSQLChange change;
        if (database instanceof MSSQLDatabase) {
            change = new RawSQLChange("THROW 50000, " + literal + ", 1");
        } else if (database instanceof MySQLDatabase) {
            change = new RawSQLChange("SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = " + literal);
        } else {
            change = new RawSQLChange("DO $stop$ BEGIN RAISE EXCEPTION USING MESSAGE = " + literal + "; END $stop$");
        }
        change.setSplitStatements(false);
        change.setStripComments(false);
        change.set(PLACEHOLDER_ATTRIBUTE, true);
        return change;
    }

    /**
     * @return whether the changeset only stops the update, until someone fills it in
     */
    public static boolean isPlaceholder(ChangeSet changeSet) {
        return changeSet.getChanges().stream().anyMatch(change -> change instanceof StopChange || change.get(PLACEHOLDER_ATTRIBUTE, false));
    }

    /**
     * An update stops at a placeholder, so everything has to come before it, except for what uses the missing object. One
     * that was filled in stays there, so that generating again doesn't change the order.
     */
    public List<ChangeSet> bringPlaceholdersToBottom(List<ChangeSet> changeSets) {
        List<ChangeSet> result = new ArrayList<>();
        List<ChangeSet> last = new ArrayList<>();
        Set<String> missing = new HashSet<>();
        for (ChangeSet changeSet : changeSets) {
            WrittenByHand object = writtenByHand.get(changeSet.getId());
            boolean waits = object != null && object.uses().stream().anyMatch(name -> missing.contains(object.key(name)));
            boolean filledIn = object != null && !ObjectTranslations.isTranslation(changeSet);
            if (waits || filledIn || isPlaceholder(changeSet)) {
                last.add(changeSet);
                if (object != null) {
                    missing.add(object.key(object.name()));
                }
            } else {
                result.add(changeSet);
            }
        }
        result.addAll(last);
        return result;
    }

    /**
     * @param uses the names of what it uses, in lower case
     */
    private record WrittenByHand(String name, String database, Set<String> uses) {
        String key(String object) {
            return database + " " + object.toLowerCase(Locale.ROOT);
        }
    }

    private void guard(ChangeSet changeSet, PreconditionContainer guard) {
        if (guard != null) {
            changeSet.setPreconditions(guard);
        } else if (!warnedUnsupported) {
            warnedUnsupported = true;
            Scope.getCurrentScope().getUI().sendMessage("WARNING: Some changesets have no check, because "
                    + databases.get(0).getDatabaseProductName() + " isn't supported in formatted SQL. Use an XML, YAML or JSON changelog to get them.");
        }
    }

    private TableMetadata metadata(Change change) {
        Table table = change.get(SOURCE_TABLE_ATTRIBUTE, Table.class);
        if (table == null) {
            return new TableMetadata();
        }
        return tables.computeIfAbsent(table.getSchema() + "." + table.getName(), name -> TableMetadata.read(table, sourceDatabase));
    }

    private static List<String> columnNames(Change change) {
        List<? extends ColumnConfig> columns = ((ChangeWithColumns<? extends ColumnConfig>) change).getColumns();
        return columns.stream().map(ColumnConfig::getName).toList();
    }

    private static boolean isData(Change change) {
        return change instanceof InsertDataChange || change instanceof LoadDataChange;
    }

    private static boolean isReplacement(Change change) {
        return (change instanceof CreateViewChange view && Boolean.TRUE.equals(view.getReplaceIfExists()))
                || (change instanceof CreateProcedureChange procedure && Boolean.TRUE.equals(procedure.getReplaceIfExists()));
    }

    /**
     * An object that is dropped and created again must not be left missing halfway. The same goes for changes that move
     * data to a new column, which include SQL of their own.
     */
    private static boolean mustStayTogether(List<Change> changes) {
        Set<ObjectKind> dropped = EnumSet.noneOf(ObjectKind.class);
        for (Change change : changes) {
            ChangeTarget target = ChangeTarget.of(change);
            if (target == null || (target.getAction() == ChangeTarget.Action.CREATE && dropped.contains(target.getKind()))) {
                return true;
            }
            if (target.getAction() == ChangeTarget.Action.DROP) {
                dropped.add(target.getKind());
            }
        }
        return false;
    }

    /**
     * Comments describe the object created before them, so they go in the same changeset. So do changes that state they
     * are for the same object.
     */
    private static List<List<Change>> groupByObject(List<Change> changes) {
        List<List<Change>> groups = new ArrayList<>();
        ChangeTarget created = null;
        ChangeTarget previous = null;
        for (Change change : changes) {
            ChangeTarget target = ChangeTarget.of(change);
            ChangeTarget declared = change.get(ChangeTarget.ATTRIBUTE, ChangeTarget.class);
            boolean describesCreated = target.getAction() == ChangeTarget.Action.REMARKS && created != null
                    && Objects.equals(created.getRelationName(), target.getRelationName());
            // changes for one object that only work together share their target
            if (describesCreated || (declared != null && declared == previous)) {
                groups.get(groups.size() - 1).add(change);
                continue;
            }
            groups.add(new ArrayList<>(List.of(change)));
            previous = declared;
            created = target.getAction() == ChangeTarget.Action.CREATE ? target : null;
        }
        return groups;
    }

    private record Row(InsertDataChange insert, RowGuard guard, String content) {
    }
}
