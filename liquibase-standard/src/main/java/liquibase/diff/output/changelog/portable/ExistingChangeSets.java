package liquibase.diff.output.changelog.portable;

import liquibase.Scope;
import liquibase.changelog.ChangeLogHistoryServiceFactory;
import liquibase.changelog.ChangeLogParameters;
import liquibase.changelog.ChangeSet;
import liquibase.changelog.DatabaseChangeLog;
import liquibase.changelog.RanChangeSet;
import liquibase.changeset.ChangeSetServiceFactory;
import liquibase.database.Database;
import liquibase.database.OfflineConnection;
import liquibase.exception.LiquibaseException;
import liquibase.exception.UnexpectedLiquibaseException;
import liquibase.parser.ChangeLogParserFactory;
import liquibase.resource.AbstractResourceAccessor;
import liquibase.resource.Resource;
import liquibase.resource.ResourceAccessor;
import liquibase.util.StreamUtil;

import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Keeps changesets that are added to an existing changelog from clashing with the ones that are already in it.
 */
public class ExistingChangeSets implements ObjectTranslations.WrittenBefore {

    /** Starts the comment of a changeset that somebody has to fill in, followed by a hash of what it is written from. */
    public static final String SOURCE_HASH = "Source hash: ";

    private final Set<String> inFile = new HashSet<>();
    private final Set<String> alreadyRan = new HashSet<>();
    private final Map<String, String> waitingSql = new HashMap<>();

    /**
     * @param changelog the file that changesets are added to
     * @param database  the database that the changelog is for
     */
    public static ExistingChangeSets read(Resource changelog, Database database) {
        ExistingChangeSets existing = new ExistingChangeSets();
        String path = changelog.getPath();
        try {
            if (StreamUtil.readStreamAsString(changelog.openInputStream()).isBlank()) {
                return existing;
            }
            ResourceAccessor accessor = new ChangelogAccessor(changelog, Scope.getCurrentScope().getResourceAccessor());
            DatabaseChangeLog parsed = ChangeLogParserFactory.getInstance().getParser(path, accessor).parse(path, new ChangeLogParameters(database), accessor);
            for (ChangeSet changeSet : parsed.getChangeSets()) {
                // changesets from included files have another path, so theirs can't clash
                if (changeSet.getChangeLog() == null || changeSet.getChangeLog() == parsed) {
                    existing.inFile.add(key(changeSet.getId(), changeSet.getAuthor()));
                    existing.waitingSql.put(changeSet.getId(), HandWrittenChangeSets.sqlOf(changeSet));
                }
            }
        } catch (LiquibaseException | IOException e) {
            throw new UnexpectedLiquibaseException("Cannot read " + path + " to see which changesets it already has: " + e.getMessage()
                    + ". Fix it, write to a new file, or use --stable-ids=false.", e);
        }
        existing.readHistory(path, database);
        existing.alreadyRan.forEach(ran -> existing.waitingSql.remove(ran.substring(0, ran.indexOf('\u0000'))));
        return existing;
    }

    private void readHistory(String path, Database database) {
        if (database.getConnection() == null || database.getConnection() instanceof OfflineConnection) {
            return;
        }
        try {
            String changelogPath = DatabaseChangeLog.normalizePath(path);
            for (RanChangeSet ran : Scope.getCurrentScope().getSingleton(ChangeLogHistoryServiceFactory.class).getChangeLogService(database).getRanChangeSets()) {
                // the path depends on where the update was run from
                String ranPath = ran.getChangeLog();
                if (ranPath == null || endsWithPath(changelogPath, ranPath) || endsWithPath(ranPath, changelogPath)) {
                    alreadyRan.add(key(ran.getId(), ran.getAuthor()));
                }
            }
        } catch (LiquibaseException e) {
            throw new UnexpectedLiquibaseException("Cannot read which changesets the compared database has run", e);
        }
    }

    private static boolean endsWithPath(String path, String end) {
        return path.equals(end) || path.endsWith("/" + end);
    }

    private static String key(String id, String author) {
        return id + "\u0000" + author;
    }

    /**
     * Leaves out changesets that are waiting in the file already. One that the database has run, and that is needed once
     * more, gets a new id.
     */
    public List<ChangeSet> merge(List<ChangeSet> changeSets) {
        List<ChangeSet> result = new ArrayList<>();
        List<String> waiting = new ArrayList<>();
        for (ChangeSet changeSet : changeSets) {
            String id = changeSet.getId();
            int number = 1;
            while (inFile.contains(key(id, changeSet.getAuthor())) && alreadyRan.contains(key(id, changeSet.getAuthor()))) {
                id = changeSet.getId() + "-" + ++number;
            }
            if (inFile.contains(key(id, changeSet.getAuthor()))) {
                waiting.add(id);
            } else {
                result.add(id.equals(changeSet.getId()) ? changeSet : withId(changeSet, id));
            }
        }
        if (!waiting.isEmpty()) {
            Scope.getCurrentScope().getUI().sendMessage("Not added, because the changelog has them and the compared database hasn't run them yet: "
                    + String.join(", ", waiting) + ". Run update and compare again to find anything that changed since.");
        }
        return result;
    }

    /**
     * A changeset that is waiting in the file isn't added again, whatever is in it.
     */
    @Override
    public String findSql(String id, String sourceHash) {
        return waitingSql.get(id);
    }

    private static ChangeSet withId(ChangeSet original, String id) {
        String context = original.getContextFilter() == null || original.getContextFilter().isEmpty() ? null : original.getContextFilter().getOriginalString();
        String dbms = original.getDbmsSet() == null || original.getDbmsSet().isEmpty() ? null : String.join(",", original.getDbmsSet());
        ChangeSet copy = ChangeSetServiceFactory.getInstance().createChangeSetService().createChangeSet(id, original.getAuthor(), original.isAlwaysRun(),
                original.isRunOnChange(), original.getFilePath(), context, dbms, null, null, original.isRunInTransaction(), original.getObjectQuotingStrategy(), null);
        copy.setCreated(original.getCreated());
        copy.setLabels(original.getLabels());
        copy.setComments(original.getComments());
        copy.setPreconditions(original.getPreconditions());
        original.getChanges().forEach(copy::addChange);
        return copy;
    }

    /**
     * Finds the changelog even when it isn't on the search path.
     */
    static class ChangelogAccessor extends AbstractResourceAccessor {
        private final Resource changelog;
        private final ResourceAccessor others;

        ChangelogAccessor(Resource changelog, ResourceAccessor others) {
            this.changelog = changelog;
            this.others = others;
        }

        @Override
        public List<Resource> getAll(String path) throws IOException {
            return path.equals(changelog.getPath()) ? List.of(changelog) : others.getAll(path);
        }

        @Override
        public List<Resource> search(String path, boolean recursive) throws IOException {
            return others.search(path, recursive);
        }

        @Override
        public List<String> describeLocations() {
            return others.describeLocations();
        }

        @Override
        public void close() {
            // the other accessor belongs to the scope
        }
    }
}
