package liquibase.command.core.helpers;

import liquibase.Scope;
import liquibase.change.ChangeFactory;
import liquibase.change.ReplaceIfExists;
import liquibase.command.AbstractCommandStep;
import liquibase.command.CommandArgumentDefinition;
import liquibase.command.CommandBuilder;
import liquibase.command.CommandScope;
import liquibase.diff.output.DiffOutputControl;
import liquibase.diff.output.changelog.portable.ChangelogOutputOptions;
import liquibase.diff.output.changelog.portable.ObjectTranslations;
import liquibase.exception.CommandValidationException;
import org.apache.commons.lang3.StringUtils;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.List;
import java.util.stream.Collectors;
import java.util.stream.Stream;

public abstract class AbstractChangelogCommandStep extends AbstractCommandStep {

    public static final String[] COMMAND_NAME = {"abstractChangelogCommandStep"};
    public static final CommandArgumentDefinition<String> RUN_ON_CHANGE_TYPES_ARG;
    public static final CommandArgumentDefinition<String> REPLACE_IF_EXISTS_TYPES_ARG;
    public static final CommandArgumentDefinition<Boolean> SKIP_OBJECT_SORTING;
    public static final CommandArgumentDefinition<Boolean> CHANGESET_GUARDS_ARG;
    public static final CommandArgumentDefinition<Boolean> STABLE_IDS_ARG;
    public static final CommandArgumentDefinition<String> TARGET_DATABASES_ARG;
    public static final CommandArgumentDefinition<String> TRANSLATE_OBJECTS_ARG;
    public static final CommandArgumentDefinition<String> TRANSLATION_MODEL_ARG;
    public static final CommandArgumentDefinition<String> TENANT_ID_ARG;
    public static final CommandArgumentDefinition<String> TENANT_COLUMN_ARG;
    // besides we have ReplaceIfExists interface, we can't use it here because it will cause Liquibase to load libraries
    // before classpath is fully setup, causing unexpected behaviors when using extensions outside of default Liquibase libraries directories
    private static final List<String> REPLACE_IF_EXISTS_TYPES_NAMES = Arrays.asList("createProcedure", "createView");

    static {
        final CommandBuilder builder = new CommandBuilder(COMMAND_NAME);
        RUN_ON_CHANGE_TYPES_ARG = builder.argument("runOnChangeTypes", String.class)
                .defaultValue("none").description("Sets runOnChange=\"true\" for changesets containing solely changes of these types (e. g. createView, createProcedure, ...).").build();
        REPLACE_IF_EXISTS_TYPES_ARG = builder.argument("replaceIfExistsTypes", String.class)
                .defaultValue("none")
                .description(String.format("Sets replaceIfExists=\"true\" for changes of these types (supported types: %s)", StringUtils.join(REPLACE_IF_EXISTS_TYPES_NAMES, ", "))).build();
        SKIP_OBJECT_SORTING = builder.argument("skipObjectSorting", Boolean.class)
                .defaultValue(false)
                .description("When true will skip object sorting. This can be useful on databases that have a lot of packages/procedures that are " +
                        "linked to each other").build();
        CHANGESET_GUARDS_ARG = builder.argument("changesetGuards", Boolean.class)
                .defaultValue(true)
                .description("Adds a precondition to every changeset, so it is skipped when the object or data row it creates already exists").build();
        STABLE_IDS_ARG = builder.argument("stableIds", Boolean.class)
                .defaultValue(true)
                .description("Names changesets after the objects they create instead of the current time, so generating the changelog again gives the same ids").build();
        TARGET_DATABASES_ARG = builder.argument("targetDatabases", String.class)
                .description("Comma separated types of database the changelog has to support besides the connected one: mssql, mysql, postgresql. Changesets that can't be shared are limited to one of them").build();
        TRANSLATE_OBJECTS_ARG = builder.argument("translateObjects", String.class)
                .description("Objects to have drafted by Claude for the databases they can't be converted for: all, or a comma separated list of triggers, types, views, procedures, functions, checks. " +
                        "Sends their source to the Claude API, and needs the liquibase-translator-claude library").build();
        TRANSLATION_MODEL_ARG = builder.argument("translationModel", String.class)
                .defaultValue(ChangelogOutputOptions.DEFAULT_MODEL)
                .description("Claude model that drafts the objects named with --translate-objects").build();
        TENANT_ID_ARG = builder.argument("tenantId", String.class)
                .description("Exports only the rows of this tenant, as a changelog that sets up any tenant. That one is passed to update as a parameter named after the tenant column, such as -Dtenant_id=42").build();
        TENANT_COLUMN_ARG = builder.argument("tenantColumn", String.class)
                .defaultValue(ChangelogOutputOptions.DEFAULT_TENANT_COLUMN)
                .description("Column that says which tenant a row is of, for --tenant-id").build();
    }

    /**
     * Passes the options about what the generated changesets look like on to {@link liquibase.diff.output.changelog.DiffToChangeLog}.
     */
    protected static void setChangelogOutputOptions(final CommandScope commandScope, final DiffOutputControl diffOutputControl) throws CommandValidationException {
        diffOutputControl.setChangelogOutputOptions(ChangelogOutputOptions.of(commandScope.getArgumentValue(CHANGESET_GUARDS_ARG), commandScope.getArgumentValue(STABLE_IDS_ARG),
                commandScope.getArgumentValue(TARGET_DATABASES_ARG), commandScope.getArgumentValue(TRANSLATE_OBJECTS_ARG), commandScope.getArgumentValue(TRANSLATION_MODEL_ARG))
                .forTenant(commandScope.getArgumentValue(TENANT_ID_ARG), commandScope.getArgumentValue(TENANT_COLUMN_ARG)));
    }

    /**
     * The other way around, for integrations that run a command with options they got in another way.
     *
     * @param options null for the defaults
     */
    public static void addChangelogOutputOptions(final CommandScope commandScope, final ChangelogOutputOptions options) {
        if (options != null) {
            commandScope.addArgumentValue(CHANGESET_GUARDS_ARG, options.isGuards());
            commandScope.addArgumentValue(STABLE_IDS_ARG, options.isStableIds());
            commandScope.addArgumentValue(TARGET_DATABASES_ARG, options.getTargetDatabases().isEmpty() ? null : String.join(",", options.getTargetDatabases()));
            commandScope.addArgumentValue(TRANSLATE_OBJECTS_ARG, ObjectTranslations.formatKinds(options.getTranslatedKinds()));
            commandScope.addArgumentValue(TRANSLATION_MODEL_ARG, options.getTranslationModel());
            if (options.isForTenant()) {
                commandScope.addArgumentValue(TENANT_ID_ARG, options.getTenantId());
                commandScope.addArgumentValue(TENANT_COLUMN_ARG, options.getTenantColumn());
            }
        }
    }

    protected static void validateChangelogOutputOptions(final CommandScope commandScope, String changelogFile) throws CommandValidationException {
        final DiffOutputControl control = new DiffOutputControl();
        setChangelogOutputOptions(commandScope, control);
        final boolean namesSchemas = Boolean.TRUE.equals(commandScope.getArgumentValue(DiffOutputControlCommandStep.INCLUDE_SCHEMA_ARG))
                || Boolean.TRUE.equals(commandScope.getArgumentValue(DiffOutputControlCommandStep.INCLUDE_CATALOG_ARG));
        if (control.getChangelogOutputOptions().isForTenant()) {
            final String diffTypes = StringUtils.trimToNull(commandScope.getArgumentValue(PreCompareCommandStep.DIFF_TYPES_ARG));
            if (diffTypes != null && !diffTypes.equalsIgnoreCase("data")) {
                throw new CommandValidationException("--tenant-id only exports rows, so it can't be combined with --diff-types=" + diffTypes);
            }
            if (commandScope.getArgumentValue(DiffOutputControlCommandStep.DATA_OUTPUT_DIR_ARG) != null) {
                throw new CommandValidationException("--tenant-id can't be combined with --data-output-directory, because values in CSV files can't depend on the tenant");
            }
        }
        control.getChangelogOutputOptions().validate(changelogFile, namesSchemas, commandScope.getArgumentValue(PreCompareCommandStep.SCHEMAS_ARG));
    }

    protected static void validateRunOnChangeTypes(final CommandScope commandScope) throws CommandValidationException {
        final Collection<String> runOnChangeTypes = new ArrayList(Arrays.asList(commandScope.getArgumentValue(RUN_ON_CHANGE_TYPES_ARG).split("\\s*,\\s*")));
        final Collection<String> supportedRunOnChangeTypes = supportedRunOnChangeTypes().collect(Collectors.toList());
        supportedRunOnChangeTypes.add("none");
        runOnChangeTypes.removeAll(supportedRunOnChangeTypes);
        if (!runOnChangeTypes.isEmpty())
            throw new CommandValidationException("Invalid types for --run-on-change-types: " + runOnChangeTypes.stream().collect(Collectors.joining(", ")));
    }

    protected static void validateReplaceIfExistsTypes(final CommandScope commandScope) throws CommandValidationException {
        final Collection<String> replaceIfExistsTypes = new ArrayList(Arrays.asList(commandScope.getArgumentValue(REPLACE_IF_EXISTS_TYPES_ARG).split("\\s*,\\s*")));
        final ChangeFactory changeFactory = Scope.getCurrentScope().getSingleton(ChangeFactory.class);
        final Collection<String> supportedReplaceIfExistsTypes = changeFactory.getDefinedChanges().stream().filter(changeType -> changeFactory.create(changeType) instanceof ReplaceIfExists).collect(Collectors.toList());
        supportedReplaceIfExistsTypes.add("none");
        replaceIfExistsTypes.removeAll(supportedReplaceIfExistsTypes);
        if (!replaceIfExistsTypes.isEmpty())
            throw new CommandValidationException("Invalid types for --replace-if-exists-types: " + replaceIfExistsTypes.stream().collect(Collectors.joining(", ")));
    }

    protected static Stream<String> supportedRunOnChangeTypes() {
        final ChangeFactory changeFactory = Scope.getCurrentScope().getSingleton(ChangeFactory.class);
        return changeFactory.getDefinedChanges().stream();
    }

}
