package liquibase.diff.output.changelog.portable;

import liquibase.database.Database;
import liquibase.exception.CommandValidationException;
import lombok.Getter;
import lombok.Setter;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Options that make a generated changelog safe to re-run and stable between runs. They travel on
 * {@link liquibase.diff.output.DiffOutputControl}; when they are absent, changelogs are generated exactly as before.
 */
@Getter
@Setter
public class ChangelogOutputOptions {

    /**
     * Author used with stable ids when none is given. The author is part of a changeset's identity, so it must not
     * depend on who runs the command.
     */
    public static final String DEFAULT_AUTHOR = "generated";

    public static final String DEFAULT_TENANT_COLUMN = "tenant_id";

    public static final String DEFAULT_MODEL = "claude-opus-5-6";

    /**
     * Give every changeset a precondition so it is skipped when its object or row already exists.
     */
    private boolean guards;

    /**
     * Derive changeset ids from the objects instead of from the current time.
     */
    private boolean stableIds;

    /**
     * The types of database that the changelog has to support besides the ones that are connected.
     */
    private List<String> targetDatabases = Collections.emptyList();

    /**
     * The kinds of object to have translated for the databases that they can't be converted for.
     */
    private Set<ObjectKind> translatedKinds = Collections.emptySet();

    /**
     * The model that translates them.
     */
    private String translationModel;

    /**
     * The tenant whose rows are exported, so that they can be used to set up other tenants, or null to export everything.
     */
    private String tenantId;

    /**
     * The column that says which tenant a row is of. The changelog gets a parameter of the same name.
     */
    private String tenantColumn = DEFAULT_TENANT_COLUMN;

    public boolean isForTenant() {
        return tenantId != null;
    }

    /**
     * @param id     null to export everything
     * @param column null for the default
     */
    public ChangelogOutputOptions forTenant(String id, String column) {
        setTenantId(id == null || id.isBlank() ? null : id.trim());
        setTenantColumn(column == null || column.isBlank() ? DEFAULT_TENANT_COLUMN : column.trim());
        return this;
    }

    public boolean isEnabled() {
        return guards || stableIds;
    }

    /**
     * @param guards           null for the default
     * @param stableIds        null for the default
     * @param targetDatabases  comma separated, or null
     * @param translateObjects comma separated kinds or "all", or null
     * @param translationModel null for the default
     */
    public static ChangelogOutputOptions of(Boolean guards, Boolean stableIds, String targetDatabases, String translateObjects, String translationModel) throws CommandValidationException {
        ChangelogOutputOptions options = new ChangelogOutputOptions();
        options.setGuards(!Boolean.FALSE.equals(guards));
        options.setStableIds(!Boolean.FALSE.equals(stableIds));
        options.setTargetDatabases(TargetDatabases.parse(targetDatabases));
        options.setTranslatedKinds(ObjectTranslations.parseKinds(translateObjects));
        options.setTranslationModel(translationModel == null ? DEFAULT_MODEL : translationModel);
        return options;
    }

    /**
     * Refuses what can't work.
     *
     * @param changelogFile null when it isn't written to a file
     * @param namesSchemas  whether the changelog has names of schemas or catalogs
     * @param schemas       comma separated schemas to include, or null
     */
    public void validate(String changelogFile, boolean namesSchemas, String schemas) throws CommandValidationException {
        List<String> unknown = targetDatabases.stream().filter(name -> !TargetDatabases.supported().contains(name)).toList();
        if (!unknown.isEmpty()) {
            throw new CommandValidationException("Invalid value for --target-databases: " + String.join(", ", unknown) + ". Supported are " + String.join(", ", TargetDatabases.supported()));
        }
        validateTenant();
        String option = isForTenant() ? "--tenant-id" : !targetDatabases.isEmpty() ? "--target-databases" : "--translate-objects";
        if (targetDatabases.isEmpty() && translatedKinds.isEmpty() && !isForTenant()) {
            return;
        }
        if (changelogFile != null && changelogFile.toLowerCase(Locale.ROOT).endsWith(".sql")) {
            throw new CommandValidationException((isForTenant() ? "A SQL changelog can't be shared by tenants, so " : "A SQL changelog is written for one database, so ") + option + " needs a changelog file ending in .xml, .yaml or .json");
        }
        if (namesSchemas) {
            throw new CommandValidationException(option + " can't be combined with --include-schema or --include-catalog" + (isForTenant() ? "" : ", because databases of different types don't have the same schemas"));
        }
        if (schemas != null && schemas.contains(",")) {
            throw new CommandValidationException(option + " can't be combined with more than one schema");
        }
        if (!translatedKinds.isEmpty() && !ObjectTranslations.isAvailable()) {
            throw new CommandValidationException("--translate-objects needs the liquibase-translator-claude library. Put its jar in the lib directory of Liquibase, or on the class path");
        }
    }

    private void validateTenant() throws CommandValidationException {
        if (!isForTenant()) {
            return;
        }
        if (!tenantId.matches("[\\w.-]+")) {
            throw new CommandValidationException("Invalid value for --tenant-id: " + tenantId);
        }
        if (!tenantColumn.matches("\\w+")) {
            throw new CommandValidationException("Invalid value for --tenant-column: " + tenantColumn);
        }
        if (!stableIds) {
            throw new CommandValidationException("--tenant-id can't be combined with --stable-ids=false, because the ids have to differ between tenants");
        }
        if (!translatedKinds.isEmpty()) {
            throw new CommandValidationException("--tenant-id can't be combined with --translate-objects, because it only exports rows");
        }
    }

    /**
     * Checks what is only known after connecting.
     *
     * @param connected the source, and the database it is compared with if there is one
     */
    public void validateDatabases(Database... connected) throws CommandValidationException {
        Set<String> types = Arrays.stream(connected).map(Database::getShortName).collect(Collectors.toSet());
        types.addAll(targetDatabases);
        if (!translatedKinds.isEmpty() && types.size() < 2) {
            throw new CommandValidationException("--translate-objects has nothing to translate, because the changelog is only for " + connected[0].getShortName() + ". Name other databases with --target-databases");
        }
        for (Database database : connected) {
            if (!(targetDatabases.isEmpty() && translatedKinds.isEmpty() && !isForTenant()) && !TargetDatabases.supports(database)) {
                throw new CommandValidationException((isForTenant() ? "--tenant-id" : targetDatabases.isEmpty() ? "--translate-objects" : "--target-databases") + " doesn't support " + database.getShortName()
                        + " as a source. Supported are " + String.join(", ", TargetDatabases.supported()));
            }
        }
    }
}
