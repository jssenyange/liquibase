package liquibase.diff.output.changelog.portable;

import liquibase.Scope;
import liquibase.change.AbstractSQLChange;
import liquibase.change.core.StopChange;
import liquibase.database.ObjectQuotingStrategy;
import liquibase.ContextExpression;
import liquibase.Labels;
import liquibase.changelog.ChangeLogParameters;
import liquibase.changelog.ChangeLogProperty;
import liquibase.changelog.ChangeSet;
import liquibase.changelog.DatabaseChangeLog;
import liquibase.exception.LiquibaseException;
import liquibase.exception.UnexpectedLiquibaseException;
import liquibase.parser.ChangeLogParserFactory;
import liquibase.resource.OpenOptions;
import liquibase.resource.Resource;
import liquibase.resource.ResourceAccessor;
import liquibase.util.StreamUtil;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * Keeps what somebody wrote in place of a placeholder when the changelog is generated again over the same file.
 */
public class HandWrittenChangeSets implements ObjectTranslations.WrittenBefore {

    private final Resource changelog;
    private final byte[] content;
    /** Everything that was in the file, by id, or null if it couldn't be read. */
    private final Map<String, ChangeSet> before;
    /** The properties of the file that aren't the same on every database. */
    private final List<ChangeLogProperty> properties;

    private HandWrittenChangeSets(Resource changelog, byte[] content, Map<String, ChangeSet> before, List<ChangeLogProperty> properties) {
        this.properties = properties;
        this.changelog = changelog;
        this.content = content;
        this.before = before;
    }

    /**
     * @param changelog the file that is about to be overwritten
     */
    public static HandWrittenChangeSets read(Resource changelog) {
        byte[] content;
        try (InputStream in = changelog.openInputStream()) {
            content = in.readAllBytes();
        } catch (IOException e) {
            throw new UnexpectedLiquibaseException("Cannot read " + changelog.getPath(), e);
        }
        Map<String, ChangeSet> before = new LinkedHashMap<>();
        List<ChangeLogProperty> properties = new ArrayList<>();
        String path = changelog.getPath();
        try {
            if (!StreamUtil.readStreamAsString(new ByteArrayInputStream(content)).isBlank()) {
                ResourceAccessor accessor = new ExistingChangeSets.ChangelogAccessor(changelog, Scope.getCurrentScope().getResourceAccessor());
                // without a database, so that parameters such as its schema name stay as they are
                DatabaseChangeLog parsed = ChangeLogParserFactory.getInstance().getParser(path, accessor).parse(path, new UnresolvedParameters(properties), accessor);
                parsed.getChangeSets().forEach(changeSet -> before.put(changeSet.getId(), changeSet));
            }
        } catch (LiquibaseException | IOException | RuntimeException e) {
            Scope.getCurrentScope().getLog(HandWrittenChangeSets.class).warning("Cannot read " + path + ", which is overwritten", e);
            return new HandWrittenChangeSets(changelog, content, null, List.of());
        }
        return new HandWrittenChangeSets(changelog, content, before, properties);
    }

    public List<ChangeLogProperty> getProperties() {
        return properties;
    }

    /**
     * Leaves a property that is only for some databases as it is, because there is no database to choose its value by.
     */
    private static class UnresolvedParameters extends ChangeLogParameters {
        private final List<ChangeLogProperty> properties;

        UnresolvedParameters(List<ChangeLogProperty> properties) {
            this.properties = properties;
        }

        @Override
        public void set(String key, Object value, ContextExpression contexts, Labels labels, String databases, boolean globalParam, DatabaseChangeLog changeLog) {
            if (databases == null || databases.isBlank()) {
                super.set(key, value, contexts, labels, databases, globalParam, changeLog);
            } else {
                ChangeLogProperty property = ChangelogProperties.property(key, String.valueOf(value), databases);
                property.setContextFilter(contexts == null || contexts.isEmpty() ? null : contexts.getOriginalString());
                property.setLabels(labels == null || labels.isEmpty() ? null : labels.toString());
                property.setGlobal(globalParam ? null : Boolean.FALSE);
                properties.add(property);
            }
        }
    }

    /**
     * Puts back what was filled in, unless the object it was written for has changed since. Then the old file is kept.
     */
    public List<ChangeSet> restore(List<ChangeSet> generated) {
        if (before == null) {
            warn("The previous " + changelog.getPath() + " couldn't be read, so nothing was taken over from it. It is kept as " + backUp());
            return generated;
        }
        Map<String, ChangeSet> remaining = new LinkedHashMap<>(before);
        remaining.values().removeIf(changeSet -> sourceHash(changeSet) == null || isEmpty(changeSet));
        List<String> outdated = new ArrayList<>();
        List<ChangeSet> result = new ArrayList<>();
        for (ChangeSet changeSet : generated) {
            remaining.remove(changeSet.getId());
            ChangeSet old = before.get(changeSet.getId());
            if (old == null || isEmpty(old) || sourceHash(changeSet) == null) {
                result.add(changeSet);
            } else if (sourceHash(changeSet).equals(sourceHash(old))) {
                if (old.getObjectQuotingStrategy() == ObjectQuotingStrategy.LEGACY) {
                    old.setObjectQuotingStrategy(null); // the default, which reading fills in
                }
                result.add(old);
            } else {
                outdated.add(changeSet.getId());
                result.add(changeSet);
            }
        }
        outdated.addAll(remaining.keySet());
        if (!outdated.isEmpty()) {
            warn("The objects behind these changesets have changed or are gone, so what was written for them was not taken over: "
                    + String.join(", ", outdated) + ". The previous changelog is kept as " + backUp());
        }
        return result;
    }

    @Override
    public String findSql(String id, String sourceHash) {
        ChangeSet old = before == null ? null : before.get(id);
        return old == null || isEmpty(old) || !sourceHash.equals(sourceHash(old)) ? null : sqlOf(old);
    }

    static String sqlOf(ChangeSet changeSet) {
        return changeSet.getChanges().stream().filter(AbstractSQLChange.class::isInstance).map(change -> ((AbstractSQLChange) change).getSql()).collect(Collectors.joining("\n"));
    }

    private static boolean isEmpty(ChangeSet changeSet) {
        return changeSet.getChanges().stream().anyMatch(StopChange.class::isInstance);
    }

    private static String sourceHash(ChangeSet changeSet) {
        String comments = changeSet.getComments();
        if (comments == null || !comments.trim().startsWith(ExistingChangeSets.SOURCE_HASH)) {
            return null;
        }
        return comments.trim().substring(ExistingChangeSets.SOURCE_HASH.length()).split("\\s", 2)[0];
    }

    private String backUp() {
        String name = changelog.getPath().replace('\\', '/');
        name = name.substring(name.lastIndexOf('/') + 1) + ".bak";
        Resource backup = changelog.resolveSibling(name);
        for (int i = 2; backup.exists(); i++) {
            // an earlier one can have something in it that is nowhere else
            backup = changelog.resolveSibling(name + i);
        }
        try (OutputStream out = backup.openOutputStream(new OpenOptions())) {
            out.write(content);
        } catch (IOException e) {
            throw new UnexpectedLiquibaseException("Cannot save the previous changelog as " + backup.getPath() + ", so it was not overwritten", e);
        }
        return backup.getPath();
    }

    private static void warn(String message) {
        Scope.getCurrentScope().getLog(HandWrittenChangeSets.class).warning(message);
        Scope.getCurrentScope().getUI().sendMessage("WARNING: " + message);
    }
}
