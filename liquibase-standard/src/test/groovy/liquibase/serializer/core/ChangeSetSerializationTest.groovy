package liquibase.serializer.core

import liquibase.Scope
import liquibase.change.CheckSum
import liquibase.change.core.StopChange
import liquibase.changelog.ChangeLogParameters
import liquibase.changelog.ChangeSet
import liquibase.changelog.DatabaseChangeLog
import liquibase.parser.ChangeLogParserFactory
import liquibase.precondition.core.PreconditionContainer
import liquibase.precondition.core.TableExistsPrecondition
import liquibase.sdk.resource.MockResourceAccessor
import liquibase.serializer.ChangeLogSerializerFactory
import spock.lang.Specification
import spock.lang.Unroll

class ChangeSetSerializationTest extends Specification {

    @Unroll
    def "a changeset with a comment, preconditions and a stop can be read again from #format"() {
        given:
        def changeSet = new ChangeSet("1", "me", false, false, "test.$format", null, null, new DatabaseChangeLog())
        def guard = new PreconditionContainer()
        guard.addNestedPrecondition(new TableExistsPrecondition(tableName: "city"))
        changeSet.preconditions = guard
        changeSet.comments = "why"
        changeSet.addChange(new StopChange(message: "write <this> yourself"))

        when:
        def out = new ByteArrayOutputStream()
        ChangeLogSerializerFactory.instance.getSerializer(format).write([changeSet], out)
        def path = "test.$format".toString()
        def accessor = new MockResourceAccessor([(path): out.toString("UTF-8")])
        def read = Scope.child([(Scope.Attr.resourceAccessor.name()): accessor], {
            ChangeLogParserFactory.instance.getParser(path, accessor).parse(path, new ChangeLogParameters(), accessor)
        } as Scope.ScopedRunnerWithReturn).changeSets[0]

        then:
        read.comments == "why"
        read.preconditions.nestedPreconditions[0].tableName == "city"
        read.changes[0].message == "write <this> yourself"
        read.changes[0].generateCheckSum() == changeSet.changes[0].generateCheckSum()

        where:
        format << ["xml", "yaml", "json"]
    }

    def "a stop keeps the checksum it always had"() {
        expect:
        new StopChange(message: "Some message").generateCheckSum() == CheckSum.parse(CHECKSUM)
    }

    static final String CHECKSUM = "9:8d1ce63fa7c5908b530d6124e78792f2"
}
