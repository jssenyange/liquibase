package liquibase.command.core.helpers

import liquibase.command.CommandScope
import liquibase.command.core.GenerateChangelogCommandStep
import liquibase.database.core.H2Database
import liquibase.database.core.MySQLDatabase
import liquibase.database.core.PostgresDatabase
import liquibase.diff.output.DiffOutputControl
import liquibase.diff.output.changelog.portable.ChangelogOutputOptions
import liquibase.exception.CommandValidationException
import spock.lang.Specification
import spock.lang.Unroll

class TargetDatabasesValidationTest extends Specification {

    @Unroll
    def "--target-databases=#targets with #file and #options is refused"() {
        given:
        def scope = new CommandScope(GenerateChangelogCommandStep.COMMAND_NAME)
        scope.addArgumentValue("targetDatabases", targets)
        options.each { name, value -> scope.addArgumentValue(name, value) }

        when:
        AbstractChangelogCommandStep.validateChangelogOutputOptions(scope, file)

        then:
        def e = thrown(CommandValidationException)
        e.message.contains(message)

        where:
        targets        | file      | options                 | message
        "mysql,oracle" | "a.xml"   | [:]                     | "oracle. Supported are mssql, mysql, postgresql"
        "mysql"        | "a.H2.SQL"| [:]                     | ".xml, .yaml or .json"
        "mysql"        | "a.xml"   | [includeSchema: true]   | "--include-schema"
        "mysql"        | "a.xml"   | [includeCatalog: true]  | "--include-schema or --include-catalog"
        "mysql"        | null      | [schemas: "one,two"]    | "more than one schema"
    }

    def "valid options are accepted"() {
        given:
        def scope = new CommandScope(GenerateChangelogCommandStep.COMMAND_NAME)
        scope.addArgumentValue("targetDatabases", targets)

        when:
        AbstractChangelogCommandStep.validateChangelogOutputOptions(scope, file)

        then:
        noExceptionThrown()

        where:
        targets                | file
        null                   | "a.mysql.sql"
        " MySQL , postgresql " | "a.yaml"
    }

    @Unroll
    def "--tenant-id=#tenant is refused with #file and #options"() {
        given:
        def scope = new CommandScope(GenerateChangelogCommandStep.COMMAND_NAME)
        scope.addArgumentValue("tenantId", tenant)
        options.each { name, value -> scope.addArgumentValue(name, value) }

        when:
        AbstractChangelogCommandStep.validateChangelogOutputOptions(scope, file)

        then:
        def e = thrown(CommandValidationException)
        e.message.contains(message)

        where:
        tenant      | file          | options                       | message
        "1"         | "a.mssql.sql" | [:]                           | ".xml, .yaml or .json"
        "1' OR 1=1" | "a.xml"       | [:]                           | "Invalid value for --tenant-id"
        "1"         | "a.xml"       | [tenantColumn: "a b"]         | "Invalid value for --tenant-column"
        "1"         | "a.xml"       | [stableIds: false]            | "--stable-ids=false"
        "1"         | "a.xml"       | [diffTypes: "tables,data"]    | "only exports rows"
        "1"         | "a.xml"       | [dataOutputDirectory: "data"] | "--data-output-directory"
        "1"         | "a.xml"       | [includeSchema: true]         | "--include-schema"
        "1"         | "a.xml"       | [schemas: "one,two"]          | "more than one schema"
        "1"         | "a.xml"       | [translateObjects: "all", targetDatabases: "mysql"] | "only exports rows"
    }

    def "--tenant-id is only for databases that it can write SQL for"() {
        when:
        new ChangelogOutputOptions().forTenant("1", null).validateDatabases(new H2Database())

        then:
        def e = thrown(CommandValidationException)
        e.message.contains("--tenant-id doesn't support h2")
    }

    def "a source that can't be converted is refused"() {
        when:
        new ChangelogOutputOptions(targetDatabases: ["mysql"]).validateDatabases(new MySQLDatabase(), new H2Database())

        then:
        def e = thrown(CommandValidationException)
        e.message.contains("h2")
    }

    @Unroll
    def "--translate-objects=#kinds is refused with #file and #options"() {
        given:
        def scope = new CommandScope(GenerateChangelogCommandStep.COMMAND_NAME)
        scope.addArgumentValue("translateObjects", kinds)
        options.each { name, value -> scope.addArgumentValue(name, value) }

        when:
        AbstractChangelogCommandStep.validateChangelogOutputOptions(scope, file)

        then:
        def e = thrown(CommandValidationException)
        e.message.contains(message)

        where:
        kinds             | file    | options               | message
        "triggers,tables" | "a.xml" | [:]                   | "tables. Supported are all, triggers, types, views, procedures, functions, checks"
        "all"             | "a.sql" | [:]                   | ".xml, .yaml or .json"
        "all"             | "a.xml" | [includeSchema: true] | "--include-schema"
        "all"             | "a.xml" | [:]                   | "liquibase-translator-claude"
    }

    def "translating needs another type of database"() {
        given:
        def options = ChangelogOutputOptions.of(null, null, null, "all", null)

        when:
        options.validateDatabases(new MySQLDatabase(), new PostgresDatabase())

        then:
        noExceptionThrown()

        when:
        options.validateDatabases(new MySQLDatabase(), new MySQLDatabase())

        then:
        def e = thrown(CommandValidationException)
        e.message.contains("nothing to translate")
    }

    def "options survive being passed to a command"() {
        given:
        def scope = new CommandScope(GenerateChangelogCommandStep.COMMAND_NAME)
        def control = new DiffOutputControl()

        when:
        AbstractChangelogCommandStep.addChangelogOutputOptions(scope, ChangelogOutputOptions.of(false, null, "MySQL, mssql", "views,triggers", "a-model"))
        AbstractChangelogCommandStep.setChangelogOutputOptions(scope, control)
        def options = control.changelogOutputOptions

        then:
        !options.guards
        options.stableIds
        options.targetDatabases == ["mysql", "mssql"]
        options.translatedKinds*.name().toSet() == ["VIEW", "TRIGGER"].toSet()
        options.translationModel == "a-model"
    }
}
