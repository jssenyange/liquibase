package liquibase.precondition.core

import liquibase.changelog.ChangeLogParameters
import liquibase.changelog.ChangeSet
import liquibase.changelog.DatabaseChangeLog
import liquibase.database.core.MockDatabase
import liquibase.exception.PreconditionFailedException
import spock.lang.Specification

class ChangeLogPropertyDefinedPreconditionTest extends Specification {

    def "evaluate global and local properties correctly"() {
        when:
        def changeLog = new DatabaseChangeLog("com/example/changelog.txt")
        def childChangelog = new DatabaseChangeLog("com/example/child.txt")
        def changeSet = new ChangeSet(childChangelog)
        def database = new MockDatabase()
        def changeLogParameters = new ChangeLogParameters(database)
        def precondition = new ChangeLogPropertyDefinedPrecondition()

        changeSet.setFilePath(childChangelog.getFilePath())

        changeLogParameters.set("globalKey", "globalValue")
        changeLogParameters.setLocal("localKey", "localValue", childChangelog)
        changeLog.setChangeLogParameters(changeLogParameters)

        then:
        precondition.setProperty(property)
        precondition.setValue(value)
        if (null == expectedEx) {
            precondition.check(database, changeLog, changeSet, null)
        } else {
            def exceptionThrown = false
            try {
                precondition.check(database, changeLog, changeSet, null)
            } catch (Throwable th) {
                assert expectedEx === th.getClass()
                exceptionThrown = true
            }
            assert exceptionThrown == true
        }

        where:
        property            | value             | expectedEx
        "globalKey"         | "globalValue"     | null
        "localKey"          | "localValue"      | null
        "nonExistentKey"    | null              | PreconditionFailedException.class
    }

    def "a property that isn't set fails a precondition of the whole changelog"() {
        given:
        def changeLog = new DatabaseChangeLog("com/example/changelog.txt")
        changeLog.setChangeLogParameters(new ChangeLogParameters(new MockDatabase()))
        def precondition = new ChangeLogPropertyDefinedPrecondition()
        precondition.setProperty("tenant_id")

        when:
        precondition.check(new MockDatabase(), changeLog, null, null)

        then:
        def e = thrown(PreconditionFailedException)
        e.failedPreconditions*.toString().join().contains("'tenant_id' was not set")
    }
}
