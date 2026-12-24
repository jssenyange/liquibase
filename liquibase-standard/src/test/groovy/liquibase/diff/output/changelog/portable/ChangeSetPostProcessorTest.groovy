package liquibase.diff.output.changelog.portable

import liquibase.change.AddColumnConfig
import liquibase.change.Change
import liquibase.change.ColumnConfig
import liquibase.change.core.*
import liquibase.changelog.ChangeSet
import liquibase.database.core.MSSQLDatabase
import liquibase.database.core.MySQLDatabase
import liquibase.database.core.PostgresDatabase
import liquibase.exception.UnexpectedLiquibaseException
import liquibase.precondition.core.*
import spock.lang.Specification
import spock.lang.Unroll

class ChangeSetPostProcessorTest extends Specification {

    private static List<ChangeSet> process(Map args = [:], Change... changes) {
        def options = new ChangelogOutputOptions(guards: args.guards != false, stableIds: args.stableIds != false)
        def databases = args.databases ?: [new PostgresDatabase()]
        def original = new ChangeSet("1", "me", false, args.runOnChange == true, "changelog.xml", "test", null, null)
        changes.each { original.addChange(it) }
        return new ChangeSetPostProcessor(options, databases[0], databases, args.sql == true).process([original], args.changed == true)
    }

    private static InsertDataChange row(Map values) {
        def insert = new InsertDataChange(tableName: "country")
        values.each { name, value -> insert.addColumn(new ColumnConfig(name: name).setValue(value as String)) }
        return insert
    }

    @Unroll
    def "#change.serializedObjectName is only run when it doesn't exist"() {
        when:
        def preconditions = process(change)[0].preconditions

        then:
        preconditions.onFail == PreconditionContainer.FailOption.MARK_RAN
        preconditions.nestedPreconditions.size() == 1
        preconditions.nestedPreconditions[0] instanceof NotPrecondition
        type.isInstance(preconditions.nestedPreconditions[0].nestedPreconditions[0])

        where:
        change                                                                                                                                                | type
        new CreateTableChange(tableName: "t")                                                                                                                 | TableExistsPrecondition
        new CreateViewChange(viewName: "v")                                                                                                                   | ViewExistsPrecondition
        new CreateSequenceChange(sequenceName: "s")                                                                                                           | SequenceExistsPrecondition
        new CreateIndexChange(tableName: "t", indexName: "i", columns: [new AddColumnConfig(name: "c")])                                                      | IndexExistsPrecondition
        new AddPrimaryKeyChange(tableName: "t", columnNames: "id")                                                                                            | PrimaryKeyExistsPrecondition
        new AddUniqueConstraintChange(tableName: "t", columnNames: "id", constraintName: "u")                                                                 | UniqueConstraintExistsPrecondition
        new AddForeignKeyConstraintChange(baseTableName: "t", baseColumnNames: "a", referencedTableName: "r", constraintName: "f")                            | ForeignKeyExistsPrecondition
        new AddColumnChange(tableName: "t", columns: [new AddColumnConfig(name: "c")])                                                                        | ColumnExistsPrecondition
    }

    @Unroll
    def "#change.serializedObjectName is only run when there is something to change"() {
        when:
        def preconditions = process(change, changed: true)[0].preconditions

        then:
        type.isInstance(preconditions.nestedPreconditions[0])

        where:
        change                                                                             | type
        new DropTableChange(tableName: "t")                                                | TableExistsPrecondition
        new DropIndexChange(tableName: "t", indexName: "i")                                | IndexExistsPrecondition
        new ModifyDataTypeChange(tableName: "t", columnName: "c", newDataType: "int")      | ColumnExistsPrecondition
        new SetTableRemarksChange(tableName: "t", remarks: "r")                            | TableExistsPrecondition
        new CreateViewChange(viewName: "v", replaceIfExists: true)                         | ViewExistsPrecondition
    }

    def "every change gets a changeset of its own that keeps the original settings"() {
        when:
        def result = process(new CreateTableChange(tableName: "a"), new CreateTableChange(tableName: "b"))

        then:
        result*.id == ["table-a", "table-b"]
        result*.author.toSet() == ["me"].toSet()
        result*.filePath.toSet() == ["changelog.xml"].toSet()
        result*.contextFilter*.toString().toSet() == ["test"].toSet()
    }

    def "comments stay with the view they describe"() {
        when:
        def result = process(new CreateViewChange(viewName: "v"),
                new SetColumnRemarksChange(tableName: "v", columnName: "a", remarks: "r"),
                new SetColumnRemarksChange(tableName: "v", columnName: "b", remarks: "r"))

        then:
        result.size() == 1
        result[0].changes.size() == 3
    }

    def "dropping and recreating an object stays in one changeset"() {
        when:
        def result = process(changed: true, new DropIndexChange(tableName: "t", indexName: "i"),
                new CreateIndexChange(tableName: "t", indexName: "i", columns: [new AddColumnConfig(name: "c")]))

        then:
        result.size() == 1
        result[0].id ==~ /replace-index-t-i-[0-9a-f]{6}/
        result[0].preconditions.nestedPreconditions[0] instanceof IndexExistsPrecondition
    }

    def "a view that is meant to be replaced isn't skipped when it exists"() {
        expect:
        process(new CreateViewChange(viewName: "v", replaceIfExists: true))[0].preconditions == null
        process(runOnChange: true, new CreateViewChange(viewName: "v"))[0].preconditions == null
    }

    def "a change that can't be checked is refused"() {
        when:
        process(new TagDatabaseChange(tag: "x"))

        then:
        def e = thrown(UnexpectedLiquibaseException)
        e.message.contains("tagDatabase")
        e.message.contains("--changeset-guards=false")
    }

    def "the options work separately"() {
        when:
        def onlyGuards = process(stableIds: false, new CreateTableChange(tableName: "a"), new CreateTableChange(tableName: "b"))
        def onlyIds = process(guards: false, new CreateTableChange(tableName: "a"))

        then:
        onlyGuards*.id == ["1", "1-2"]
        onlyGuards.every { it.preconditions != null }
        onlyIds*.id == ["table-a"]
        onlyIds[0].preconditions == null
    }

    def "rows without a key are compared on all values, and duplicates are kept"() {
        when:
        def result = process(row(code: "UG", name: "Uganda"), row(code: "KE", name: null), row(code: "UG", name: "Uganda"))
        def checks = result.collect { it.preconditions.nestedPreconditions[0] as SqlPrecondition }

        then:
        checks*.expectedResult == ["0", "0", "0"]
        checks*.sql.toSet() == [
                "SELECT COUNT(*) FROM country WHERE code = 'KE' AND name IS NULL",
                "SELECT COUNT(*) FROM country WHERE code = 'UG' AND name = 'Uganda'",
                "SELECT CASE WHEN COUNT(*) < 2 THEN 0 ELSE 1 END FROM country WHERE code = 'UG' AND name = 'Uganda'"].toSet()
        result*.id.toSet().size() == 3
    }

    def "the order in which rows are read doesn't matter without a key"() {
        given:
        def rows = [[code: "UG"], [code: "KE"], [code: "TZ"]]

        expect:
        process(rows.collect { row(it) } as Change[])*.id == process(rows.reverse().collect { row(it) } as Change[])*.id
    }

    def "checks in formatted SQL fit on one line"() {
        when:
        def result = process(sql: true, databases: [database], row(code: "a\nb'c"))
        def check = result[0].preconditions.nestedPreconditions[0] as SqlPrecondition

        then:
        check.sql.endsWith(expected)

        where:
        database               | expected
        new PostgresDatabase() | "WHERE \"code\" = ('a' || chr(10) || 'b''c')"
        new MSSQLDatabase()    | "WHERE code = ('a' + char(10) + 'b''c')"
        new MySQLDatabase()    | "WHERE code = 'a\\nb''c'"
    }

    def "only the check for the database in use is run when there are several"() {
        when:
        def result = process(databases: [new MSSQLDatabase(), new PostgresDatabase()], row(code: "C\u00f4te"))
        def or = result[0].preconditions.nestedPreconditions[0]

        then:
        or instanceof OrPrecondition
        or.nestedPreconditions*.nestedPreconditions*.first()*.type == ["mssql", "postgresql"]
        or.nestedPreconditions*.nestedPreconditions*.last()*.sql.every { it.contains("COUNT(*)") }
    }
}
