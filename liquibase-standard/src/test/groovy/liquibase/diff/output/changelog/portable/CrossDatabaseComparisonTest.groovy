package liquibase.diff.output.changelog.portable

import liquibase.database.Database
import liquibase.diff.ObjectDifferences
import liquibase.diff.compare.CompareControl
import liquibase.snapshot.EmptyDatabaseSnapshot
import liquibase.statement.DatabaseFunction
import liquibase.structure.DatabaseObject
import liquibase.structure.core.*
import spock.lang.Specification
import spock.lang.Unroll

class CrossDatabaseComparisonTest extends Specification {

    static Column column(String type, Object defaultValue = null, String table = "item") {
        def relation = new Table().setName(table).setSchema(new Schema(new Catalog("lbcat"), "dbo"))
        def column = new Column("value").setRelation(relation).setType(new DataType(type)).setNullable(true).setDefaultValue(defaultValue)
        relation.addColumn(column)
        return column
    }

    static CrossDatabaseComparison comparison(String source, List<DatabaseObject> wanted, String target, List<DatabaseObject> found) {
        def snapshots = [[source, wanted], [target, found]].collect { name, objects ->
            Database database = PortableTypesTest.database(name)
            return new EmptyDatabaseSnapshot(database) {
                @Override
                <T extends DatabaseObject> Set<T> get(Class<T> type) {
                    return objects.findAll { type.isInstance(it) } as Set
                }
            }
        }
        return new CrossDatabaseComparison(snapshots[0], snapshots[1])
    }

    static ObjectDifferences differences(Map<String, List> fields) {
        def differences = new ObjectDifferences(new CompareControl())
        fields.each { name, values -> differences.addDifference(name, values[0], values[1]) }
        return differences
    }

    @Unroll
    def "#source #type and #target #actual are the same: #same"() {
        given:
        def wanted = column(type)
        def found = column(actual)

        expect:
        comparison(source, [wanted.relation], target, [found.relation]).isDifferent(wanted, differences(type: [wanted.type, found.type])) != same

        where:
        source       | type            | target       | actual          | same
        "mssql"      | "nvarchar(50)"  | "postgresql" | "varchar(50)"   | true
        "mssql"      | "nvarchar(50)"  | "postgresql" | "varchar(40)"   | false
        "mssql"      | "money"         | "mysql"      | "decimal(19,4)" | true
        "mssql"      | "money"         | "mysql"      | "decimal(10,4)" | false
        "mssql"      | "datetime2(7)"  | "postgresql" | "timestamp"     | true
        "mysql"      | "tinyint(1)"    | "mssql"      | "bit"           | true
        "mysql"      | "int unsigned"  | "mssql"      | "int"           | false
        "postgresql" | "jsonb"         | "mysql"      | "json"          | true
        "postgresql" | "text"          | "mssql"      | "nvarchar(max)" | true
        "postgresql" | "text"          | "mssql"      | "nvarchar(20)"  | false
    }

    @Unroll
    def "default #value for #type and #actual are the same: #same"() {
        given:
        def wanted = column(type, value)
        def found = column(targetType, actual)

        expect:
        comparison("mssql", [wanted.relation], "postgresql", [found.relation]).isDifferent(wanted, differences(defaultValue: [value, actual])) != same

        where:
        type               | value                          | targetType  | actual                                    | same
        "datetime"         | new DatabaseFunction("getdate()") | "timestamp(3)" | new DatabaseFunction("CURRENT_TIMESTAMP") | true
        "datetime"         | new DatabaseFunction("getdate()") | "timestamp(3)" | new DatabaseFunction("fixed_time()")    | false
        "uniqueidentifier" | new DatabaseFunction("newid()") | "uuid"      | new DatabaseFunction("gen_random_uuid()")  | true
        "bit"              | 1                              | "boolean"   | true                                       | true
        "bit"              | 0                              | "boolean"   | true                                       | false
        "varchar(9)"       | "a"                            | "varchar(9)"| "a"                                        | true
        "varchar(9)"       | "a"                            | "varchar(9)"| "b"                                        | false
        "int"              | 3                              | "integer"   | null                                       | false
        // can't be converted, so whatever was written by hand is right
        "int"              | new DatabaseFunction("dbo.f()") | "integer"  | new DatabaseFunction("f()")                | true
        "int"              | new DatabaseFunction("dbo.f()") | "integer"  | null                                       | false
    }

    def "only what every database has is compared for keys"() {
        given:
        def comparison = comparison("postgresql", [], "mysql", [])

        expect:
        !comparison.isDifferent(new PrimaryKey(), differences(name: ["pk", "PRIMARY"]))
        comparison.isDifferent(new PrimaryKey(), differences(columns: ["a", "b"]))
        !comparison.isDifferent(new ForeignKey(), differences(deleteRule: [ForeignKeyConstraintType.importedKeyNoAction, ForeignKeyConstraintType.importedKeyRestrict]))
        comparison.isDifferent(new ForeignKey(), differences(deleteRule: [ForeignKeyConstraintType.importedKeyNoAction, ForeignKeyConstraintType.importedKeyCascade]))
    }

    def "a table stays while a view reads it"() {
        given:
        def used = column("int", null, "used")
        def unused = column("int", null, "unused")
        def view = new View(name: "v", schema: new Schema("lbcat", "public"), definition: "SELECT value FROM used")
        def comparison = comparison("mssql", [], "postgresql", [used.relation, unused.relation, view])

        expect:
        comparison.isUsedByView(used.relation)
        comparison.isUsedByView(used)
        !comparison.isUsedByView(unused.relation)
        !comparison.isUsedByView(unused)
    }

    def "the index that MySQL makes for a foreign key stays"() {
        given:
        def table = column("int").relation
        def fk = new ForeignKey("fk_item").setForeignKeyTable(table)

        expect:
        comparison("mssql", [], "mysql", [table, fk]).isInBoth(new Index("fk_item", null, null, "item").setRelation(table), false)
        !comparison("mssql", [], "mysql", [table, fk]).isInBoth(new Index("ix_item", null, null, "item").setRelation(table), false)
    }
}
