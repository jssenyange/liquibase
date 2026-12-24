package liquibase.diff.output.changelog.portable

import liquibase.database.core.PostgresDatabase
import liquibase.statement.DatabaseFunction
import liquibase.structure.core.*
import spock.lang.Specification

class ObjectSorterTest extends Specification {

    def table(String name, Object defaultValue = null) {
        def table = new Table().setName(name)
        table.addColumn(new Column("id").setRelation(table).setType(new DataType("int")).setDefaultValue(defaultValue))
        return table
    }

    def function(String name, String body, String arguments = "") {
        return new Function().setName("$name($arguments)".toString()).setFunctionName(name).setArguments(arguments)
                .setBody("CREATE FUNCTION $name($arguments) AS \$\$ $body \$\$".toString())
    }

    def view(String name, String definition) {
        def view = new View().setName(name)
        view.setDefinition(definition)
        return view
    }

    List<String> sort(List objects) {
        return new ObjectSorter(objects, new PostgresDatabase()).sort()*.name
    }

    def "types come before tables, and data before whatever reacts to it"() {
        given:
        def city = table("city")
        def key = new ForeignKey().setName("fk")
        key.foreignKeyTable = city
        key.primaryKeyTable = city

        expect:
        sort([new Trigger().setName("tr").setTableName("city").setBody("x"), view("v", "SELECT 1"), key,
              new CheckConstraint().setName("ck").setTableName("city").setBody("CHECK (id > 0)"),
              new Data().setTable(city), city, new UserDefinedType().setName("mood").setBody("AS ENUM ()")]) ==
                ["mood", "city", "city", "fk", "ck", "v", "tr"]
    }

    def "objects move up to where they are needed"() {
        expect:
        sort([table("city", new DatabaseFunction("next_id()")), view("a", "SELECT * FROM b"), view("b", "SELECT 1"),
              function("next_id", "SELECT helper()"), function("helper", "SELECT 1")]) ==
                ["helper()", "next_id()", "city", "b", "a"]
    }

    def "a name that isn't called is not a function"() {
        expect:
        sort([function("a", "SELECT b, 'b()' /* b() */ FROM x"), function("b", "SELECT 1")]) == ["a()", "b()"]
    }

    def "an overloaded function that calls the other comes after it"() {
        expect:
        sort([function("f", "SELECT f(1, 2)", "a"), function("f", "SELECT 1", "b")]) == ["f(b)", "f(a)"]
    }

    def "when objects refer to each other, the function comes first"() {
        expect:
        sort([table("city", new DatabaseFunction("next_id()")), function("next_id", "SELECT max(id) FROM city")]) == ["next_id()", "city"]
    }

    def "triggers that fire together keep their order"() {
        given:
        def first = new Trigger().setName("z").setTableName("city").setBody("x")
        first.setAttribute("firesOn", "BEFORE INSERT")
        first.setAttribute("firingOrder", 1)
        def second = new Trigger().setName("a").setTableName("city").setBody("x")
        second.setAttribute("firesOn", "BEFORE INSERT")
        second.setAttribute("firingOrder", 2)

        expect:
        sort([second, first]) == ["z", "a"]
    }
}
