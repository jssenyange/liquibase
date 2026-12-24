package liquibase.diff.compare.core

import liquibase.database.core.MSSQLDatabase
import liquibase.database.core.PostgresDatabase
import liquibase.diff.compare.CompareControl
import liquibase.diff.compare.DatabaseObjectComparatorFactory
import liquibase.structure.core.*
import spock.lang.Specification
import spock.lang.Unroll

class SchemaLogicComparatorTest extends Specification {

    @Unroll
    def "#one and #other differ: #different"() {
        when:
        def differences = DatabaseObjectComparatorFactory.instance.findDifferences(new StoredProcedure().setName("p").setBody(one),
                new StoredProcedure().setName("p").setBody(other), new MSSQLDatabase(), new CompareControl())

        then:
        differences.hasDifferences() == different

        where:
        one                                    | other                                        | different
        "CREATE PROCEDURE p AS SELECT 1"       | "create or alter  procedure [dbo].[p] AS\r\n\tSELECT  1;" | false
        "CREATE PROCEDURE p AS SELECT 1"       | "CREATE PROCEDURE p @x INT AS SELECT 1"      | true
        "CREATE PROCEDURE p AS SELECT 'a  b'"  | "CREATE PROCEDURE p AS SELECT 'a b'"         | true
        "CREATE PROCEDURE p AS SELECT 1 -- x"  | "CREATE PROCEDURE p AS SELECT 1 -- y"        | true
    }

    def "names of PostgreSQL routines match those of other databases without their arguments"() {
        given:
        def factory = DatabaseObjectComparatorFactory.instance
        def database = new PostgresDatabase()
        def f = { String name, String arguments -> new Function().setName(arguments == null ? name : "$name($arguments)".toString()).setFunctionName(name).setArguments(arguments) }

        expect:
        factory.isSameObject(f("f", "integer"), f("f", null), null, database)
        !factory.isSameObject(f("f", "integer"), f("f", "text"), null, database)
        !factory.isSameObject(f("f", "integer"), f("g", null), null, database)
        factory.hash(f("f", "integer"), null, database).toList().contains("f")
    }

    def "triggers on different tables are different objects"() {
        expect:
        !DatabaseObjectComparatorFactory.instance.isSameObject(new Trigger().setName("t").setTableName("a"),
                new Trigger().setName("t").setTableName("b"), null, new PostgresDatabase())
    }
}
