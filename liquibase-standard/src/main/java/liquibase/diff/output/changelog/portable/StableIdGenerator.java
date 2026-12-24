package liquibase.diff.output.changelog.portable;

import liquibase.change.Change;
import liquibase.exception.UnexpectedLiquibaseException;
import liquibase.serializer.core.string.StringChangeLogSerializer;
import org.apache.commons.lang3.StringUtils;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Builds changeset ids from what the changeset is about, so that generating the same objects again gives the same ids.
 */
public class StableIdGenerator {

    /** DATABASECHANGELOG.ID holds 255 characters. The rest leaves room for a hash and a database name. */
    static final int MAX_LENGTH = 200;
    private static final int HASH_LENGTH = 6;
    private static final String SEPARATOR = "-";

    private final Set<String> usedIds = new HashSet<>();
    private final int maxLength;

    public StableIdGenerator() {
        this(MAX_LENGTH);
    }

    /**
     * @param maxLength how long the ids may be, without a hash and a database name
     */
    StableIdGenerator(int maxLength) {
        this.maxLength = maxLength;
    }

    /**
     * Creates the id for a changeset that acts on a database object.
     */
    public String idFor(ChangeTarget target, List<Change> changes) {
        return idFor(target, changes, null);
    }

    /**
     * @param database the name of the database that this version of the changeset is for, or null if there is only one
     */
    public String idFor(ChangeTarget target, List<Change> changes, String database) {
        String content = contentOf(changes);
        List<String> parts = new ArrayList<>();
        boolean repeatable = false;
        switch (target.getAction()) {
            case ALTER -> {
                parts.add(changes.get(0).getSerializedObjectName().toLowerCase(Locale.ROOT));
                repeatable = true;
            }
            case DROP, REPLACE -> {
                parts.add(target.getAction().name().toLowerCase(Locale.ROOT));
                parts.add(target.getKind().getIdPrefix());
                repeatable = true;
            }
            case REMARKS -> {
                parts.add("remarks");
                repeatable = true;
            }
            default -> parts.add(target.getKind().getIdPrefix());
        }

        String relation = target.getTableName();
        if (relation == null) {
            parts.add(qualify(target, target.getName()));
        } else if (target.getKind() == ObjectKind.PRIMARY_KEY) {
            // a table has only one
            parts.add(qualify(target, relation));
        } else {
            parts.add(qualify(target, relation));
            // Databases such as SQL Server make up a random name for unnamed constraints, so constraints are identified
            // by their columns where possible.
            if (!target.getColumns().isEmpty() && target.getKind() != ObjectKind.INDEX) {
                parts.addAll(target.getColumns());
                if (target.getReferencedTableName() != null) {
                    parts.add(target.getReferencedTableName());
                }
            } else if (target.getName() != null && !target.getName().equals(relation)) {
                parts.add(target.getName());
            } else if (target.getName() == null) {
                parts.addAll(target.getColumns());
            }
        }
        if (StringUtils.isNotEmpty(target.getSignature())) {
            parts.add(target.getSignature().replace(", ", SEPARATOR).replace(' ', '_'));
        }

        String id = toId(parts);
        if (repeatable) {
            // the same object can be changed many times, each time in a different way
            id += SEPARATOR + hash(content);
        }
        return unique(database == null ? id : id + SEPARATOR + database, content);
    }

    /**
     * Creates the id for one row.
     *
     * @param keyValues the values of the row's key, or null when it has none
     * @param content   the whole row, which identifies it when it has no key
     * @param duplicate 1 for the first row with this content, 2 for the second and so on
     * @param database  the name of the database that this version of the changeset is for, or null if there is only one
     */
    public String idForRow(ChangeTarget target, List<String> keyValues, String content, int duplicate, String database) {
        List<String> parts = new ArrayList<>();
        parts.add(ObjectKind.ROW.getIdPrefix());
        parts.add(qualify(target, target.getTableName()));
        boolean ambiguous = false;
        if (keyValues == null) {
            parts.add("row");
            parts.add(hash(content) + hash(content + "#"));
        } else {
            parts.addAll(keyValues);
            ambiguous = keyValues.size() > 1 && keyValues.stream().anyMatch(value -> value.contains(SEPARATOR));
        }
        String id = toId(parts);
        if (ambiguous) {
            // ("a-b", "c") and ("a", "b-c") would otherwise look the same
            id += SEPARATOR + hash(String.join("\u0000", keyValues));
        }
        if (duplicate > 1) {
            id += SEPARATOR + duplicate;
        }
        return unique(database == null ? id : id + SEPARATOR + database, content);
    }

    /**
     * Creates an id from plain words, for changesets that don't create an object themselves.
     */
    public String idFor(String prefix, ChangeTarget target, String content) {
        return unique(toId(List.of(prefix, qualify(target, target.getRelationName()))), content);
    }

    private static String qualify(ChangeTarget target, String name) {
        return target.getSchemaName() == null ? name : target.getSchemaName() + "." + name;
    }

    private String toId(List<String> parts) {
        String readable = String.join(SEPARATOR, parts);
        String id = readable.replaceAll("[^A-Za-z0-9_.-]", "_");
        boolean changed = !id.equals(readable);
        if (id.length() > maxLength) {
            id = id.substring(0, maxLength);
            changed = true;
        }
        return changed ? id + SEPARATOR + hash(readable) : id;
    }

    private String unique(String id, String content) {
        if (usedIds.add(id.toLowerCase(Locale.ROOT))) {
            return id;
        }
        // For example two unique constraints on the same columns
        String withHash = id + SEPARATOR + hash(content);
        if (usedIds.add(withHash.toLowerCase(Locale.ROOT))) {
            return withHash;
        }
        throw new UnexpectedLiquibaseException("Two changesets would get the id '" + withHash + "'. Exclude one of the " +
                "objects, or use --stable-ids=false.");
    }

    static String contentOf(List<Change> changes) {
        StringChangeLogSerializer serializer = new StringChangeLogSerializer();
        return changes.stream().map(change -> serializer.serialize(change, false)).collect(Collectors.joining("\n"));
    }

    static String hash(String content) {
        return sha256(content).substring(0, HASH_LENGTH);
    }

    static String sha256(String content) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(content.getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder();
            for (byte b : digest) {
                hex.append(String.format("%02x", b));
            }
            return hex.toString();
        } catch (NoSuchAlgorithmException e) {
            throw new UnexpectedLiquibaseException(e);
        }
    }
}
