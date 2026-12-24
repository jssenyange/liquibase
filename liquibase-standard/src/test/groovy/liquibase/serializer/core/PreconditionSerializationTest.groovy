package liquibase.serializer.core

import liquibase.change.core.CreateTableChange
import liquibase.changelog.ChangeLogParameters
import liquibase.changelog.ChangeSet
import liquibase.parser.ChangeLogParserFactory
import liquibase.precondition.core.*
import liquibase.sdk.resource.MockResourceAccessor
import liquibase.serializer.ChangeLogSerializerFactory
import spock.lang.Specification
import spock.lang.Unroll

class PreconditionSerializationTest extends Specification {

    @Unroll
    def "preconditions written to #format are read back"() {
        given:
        def not = new NotPrecondition()
        not.addNestedPrecondition(new TableExistsPrecondition(tableName: "t"))
        def and = new AndPrecondition()
        and.addNestedPrecondition(new DBMSPrecondition(type: "mssql"))
        and.addNestedPrecondition(new SqlPrecondition(expectedResult: "0", sql: "SELECT COUNT(*) FROM t WHERE a = 'x'"))
        def or = new OrPrecondition()
        or.addNestedPrecondition(and)
        def preconditions = new PreconditionContainer(onFail: PreconditionContainer.FailOption.MARK_RAN)
        preconditions.addNestedPrecondition(not)
        preconditions.addNestedPrecondition(or)

        def changeSet = new ChangeSet("1", "me", false, false, "changelog.$format", null, null, null)
        changeSet.preconditions = preconditions
        changeSet.addChange(new CreateTableChange(tableName: "t"))

        when:
        def out = new ByteArrayOutputStream()
        def file = "changelog.$format".toString()
        ChangeLogSerializerFactory.instance.getSerializer(file).write([changeSet], out)
        def resources = new MockResourceAccessor([(file): out.toString("UTF-8")])
        def read = ChangeLogParserFactory.instance.getParser(file, resources).parse(file, new ChangeLogParameters(), resources).changeSets[0].preconditions

        then:
        read.onFail == PreconditionContainer.FailOption.MARK_RAN
        read.nestedPreconditions*.class == [NotPrecondition, OrPrecondition]
        read.nestedPreconditions[0].nestedPreconditions[0].tableName == "t"
        def readAnd = read.nestedPreconditions[1].nestedPreconditions[0]
        readAnd.nestedPreconditions[0].type == "mssql"
        readAnd.nestedPreconditions[1].expectedResult == "0"
        readAnd.nestedPreconditions[1].sql == "SELECT COUNT(*) FROM t WHERE a = 'x'"

        where:
        format << ["xml", "yaml", "json"]
    }
}
