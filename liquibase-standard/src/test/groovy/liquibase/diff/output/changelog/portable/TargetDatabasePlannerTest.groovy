package liquibase.diff.output.changelog.portable

import liquibase.CatalogAndSchema
import liquibase.change.core.AddForeignKeyConstraintChange
import liquibase.change.core.CreateTableChange
import liquibase.change.core.DropTableChange
import liquibase.change.core.RawSQLChange
import liquibase.change.core.StopChange
import liquibase.changelog.ChangeLogParameters
import liquibase.changelog.DatabaseChangeLog
import liquibase.database.Database
import liquibase.diff.DiffResult
import liquibase.diff.compare.CompareControl
import liquibase.diff.output.DiffOutputControl
import liquibase.diff.output.changelog.DiffToChangeLog
import liquibase.parser.ChangeLogParserFactory
import liquibase.resource.DirectoryResourceAccessor
import liquibase.serializer.core.string.StringChangeLogSerializer
import liquibase.snapshot.EmptyDatabaseSnapshot
import liquibase.snapshot.SnapshotControl
import liquibase.structure.core.*
import liquibase.statement.DatabaseFunction
import spock.lang.Specification
import spock.lang.TempDir
import spock.lang.Unroll

/**
 * Uses the whole step from differences to changesets, without a connection.
 */
class TargetDatabasePlannerTest extends Specification {

    @TempDir
    File folder

    static final Schema SCHEMA = new Schema(new Catalog("lbcat"), "dbo")

    static final Class[] TYPES = [Schema, Catalog, Table, View, Column, Index, ForeignKey, Sequence, Trigger, UserDefinedType]

    static Table table(String name, Map<String, String> columns) {
        def table = new Table().setName(name).setSchema(SCHEMA)
        columns.each { column, type -> table.addColumn(new Column(column).setRelation(table).setType(new DataType(type)).setNullable(true)) }
        return table
    }

    static Trigger trigger(String table) {
        return new Trigger().setName("audit").setTableName(table).setSchema(SCHEMA).setBody("CREATE TRIGGER audit ON $table AFTER INSERT AS SELECT 1".toString())
    }

    protected List generate(String source, String comparison, List<String> targets, List missing, List unexpected = [], Set<ObjectKind> translated = []) {
        return writer(source, comparison, targets, missing, unexpected, translated).generateChangeSets()
    }

    protected DiffToChangeLog writer(String source, String comparison, List<String> targets, List missing, List unexpected = [], Set<ObjectKind> translated = []) {
        Database reference = TargetDatabases.include([], [source])[0]
        Database compared = TargetDatabases.include([], [comparison])[0]
        def control = new CompareControl()
        def snapshot = new EmptyDatabaseSnapshot(reference, new SnapshotControl(reference, false, TYPES)) {
            @Override
            <T extends liquibase.structure.DatabaseObject> Set<T> get(Class<T> type) {
                return missing.findAll { type.isInstance(it) } as Set
            }
        }
        def diff = new DiffResult(snapshot, new EmptyDatabaseSnapshot(compared, new SnapshotControl(compared, false, TYPES)), control)
        missing.each { diff.addMissingObject(it) }
        unexpected.each { diff.addUnexpectedObject(it) }
        def options = new ChangelogOutputOptions()
        options.guards = true
        options.stableIds = true
        options.targetDatabases = targets
        options.translatedKinds = translated
        options.translationModel = "test-model"
        def output = new DiffOutputControl(false, false, false, null)
        output.changelogOutputOptions = options
        return new DiffToChangeLog(diff, output)
    }

    def "a table is shared, unless a database needs more than another name for a type"() {
        when:
        def changeSets = generate("mysql", "mysql", ["mssql", "postgresql"], [table("numbers", [a: "int"]), table("prices", [a: "year"]), table("sizes", [a: "enum('s','m')"])])

        then:
        changeSets*.id.containsAll(["table-numbers", "table-prices"])
        changeSets.findAll { it.id.startsWith("table-sizes-") }.every { it.dbmsSet.size() == 1 }
        changeSets.count { it.id.startsWith("table-sizes-") } == 3
    }

    def "a trigger is written for its own database, and stops the others at the end"() {
        when:
        def changeSets = generate("mssql", "mssql", ["mysql"], [trigger("numbers"), table("numbers", [id: "int"])])

        then:
        changeSets*.id == ["table-numbers", "trigger-numbers-audit-mssql", "trigger-numbers-audit-mysql"]
        changeSets[1].changes[0] instanceof RawSQLChange
        changeSets[2].changes[0].message.contains("trigger audit on numbers")
        changeSets[2].comments.startsWith(ExistingChangeSets.SOURCE_HASH)
        changeSets[2].preconditions.onSqlOutput.toString() == "TEST"
    }

    def "comparing different types of database converts what is missing and drops no logic"() {
        given:
        def old = new Trigger().setName("only_here").setTableName("numbers").setSchema(SCHEMA).setBody("CREATE TRIGGER only_here")

        when:
        def changeSets = generate("mssql", "postgresql", [], [table("prices", [changed: "rowversion"]), trigger("prices")], [old])

        then: "there is only the compared database, so nothing is limited to one"
        changeSets*.id == ["table-prices", "trigger-prices-audit"]
        changeSets.every { !it.dbmsSet }
        changeSets[0].changes[0].columns[0].type == "bytea"
        changeSets[1].changes[0].message.contains("Its source is: CREATE TRIGGER audit")
        changeSets.every { !it.changes.any { it instanceof DropTableChange } }
    }

    def "a name that is used twice gets the table in front where it has to be unique"() {
        given:
        def first = table("first", [id: "int"])
        def second = table("second", [id: "int"])
        def indexes = [first, second].collect { new Index("ix_id", null, null, it.name, it.columns[0]).setRelation(it) }

        when:
        def changeSets = generate("mysql", "mysql", ["postgresql"], [first, second] + indexes)
        def names = changeSets.findAll { it.id.startsWith("index-") }.collectEntries { [it.id, it.changes[0].indexName] }

        then:
        names == ["index-first-ix_id-mysql": "ix_id", "index-first-ix_id-postgresql": "first_ix_id",
                  "index-second-ix_id-mysql": "ix_id", "index-second-ix_id-postgresql": "second_ix_id"]
    }

    @Unroll
    def "an index on the rows where #filter becomes #expected on #target"() {
        given:
        def city = table("city", [name: "varchar(20)", active: source == "mssql" ? "bit" : "boolean"])
        def index = new Index("ix", null, null, "city", city.columns[0]).setRelation(city).setUnique(unique)
        index.setAttribute(ConstraintOptions.FILTER, filter)

        when:
        def changeSets = generate(source, source, [target], [city, index])
        def change = changeSets.find { it.id == "index-city-ix-$target".toString() }.changes[0]

        then:
        change instanceof StopChange ? expected == null : change.sql.replaceAll(/["\[\]`]/, "").endsWith(expected)

        where:
        source       | target       | unique | filter                                | expected
        "mssql"      | "postgresql" | true   | "([active]=(1))"                      | "(name) WHERE (active=TRUE)"
        "mssql"      | "mysql"      | true   | "([active]=(1))"                      | "(((CASE WHEN (active=1) THEN name END)))"
        "mssql"      | "mysql"      | false  | "([active]=(1))"                      | "ON city (name)"
        "postgresql" | "mssql"      | true   | "active"                              | "(name) WHERE active = 1"
        "postgresql" | "mssql"      | true   | "((active) AND (name IS NOT NULL))"    | "(name) WHERE ((active = 1) AND (name IS NOT NULL))"
        "postgresql" | "mssql"      | true   | "(active OR (name IS NULL))"          | null
        "postgresql" | "mssql"      | false  | "(active OR (name IS NULL))"          | "ON city (name)"
    }

    @Unroll
    def "a foreign key that is disabled: #disabled, not checked: #notTrusted"() {
        given:
        def city = table("city", [id: "int", parent: "int"])
        def key = new ForeignKey(name: "fk", foreignKeyTable: city, foreignKeyColumns: [city.columns[1]], primaryKeyTable: city, primaryKeyColumns: [city.columns[0]])
        key.setAttribute(ConstraintOptions.DISABLED, disabled)
        key.setAttribute(ConstraintOptions.NOT_TRUSTED, notTrusted)

        when:
        def changeSets = generate("mssql", "mssql", ["postgresql", "mysql"], [city, key]).findAll { it.id.startsWith("foreignkey") }
        def changes = changeSets.find { !it.dbmsSet || "mssql" in it.dbmsSet }.changes
        def sql = changes.findAll { it instanceof RawSQLChange }*.sql.join(";")

        then:
        changeSets.collectMany { it.dbmsSet ?: ["mssql", "postgresql", "mysql"] } as Set == expected as Set
        disabled || notTrusted ? sql.contains("WITH NOCHECK ADD CONSTRAINT") : changes[0] instanceof AddForeignKeyConstraintChange
        !disabled || sql.contains("NOCHECK CONSTRAINT fk")

        where:
        disabled | notTrusted | expected
        false    | false      | ["mssql", "postgresql", "mysql"]
        false    | true       | ["mssql", "postgresql", "mysql"]
        true     | true       | ["mssql"]
    }

    def "a foreign key that refers to its own columns is left out on MySQL, and a long name is shortened"() {
        given:
        def name = "fk_" + "n" * 70
        def city = table("city", [id: "int", parent: "int"])
        def own = new ForeignKey(name: "fk_own", foreignKeyTable: city, foreignKeyColumns: [city.columns[0]], primaryKeyTable: city, primaryKeyColumns: [city.columns[0]])
        def named = new ForeignKey(name: name, foreignKeyTable: city, foreignKeyColumns: [city.columns[1]], primaryKeyTable: city, primaryKeyColumns: [city.columns[0]])

        when:
        def changeSets = generate("mssql", "mssql", ["postgresql", "mysql"], [city, own, named])
        def names = changeSets.findAll { it.id.startsWith("foreignkey-city-parent") }.collectEntries { [it.dbmsSet[0], it.changes[0].constraintName] }

        then:
        changeSets.find { it.id == "foreignkey-city-id-city" }.dbmsSet == ["mssql", "postgresql"] as Set
        names.mssql == name
        names.mysql.length() <= 63
        names.mysql.startsWith("fk_nnn")
        names.postgresql == names.mysql
    }

    /** The changelog as an update on this database reads it. */
    static DatabaseChangeLog read(File file, String database) {
        def accessor = new DirectoryResourceAccessor(file.parentFile)
        return ChangeLogParserFactory.instance.getParser(file.name, accessor).parse(file.name, new ChangeLogParameters(TargetDatabases.include([], [database])[0]), accessor)
    }

    static Map<String, String> columnTypes(File file, String id, String database) {
        return read(file, database).changeSets.find { it.id == id }.changes[0].columns.collectEntries { [it.name, it.type] }
    }

    static Table person() {
        def person = table("person", [name: "nvarchar(50)", title: "nvarchar(200)", note: "nvarchar(max)", born: "datetimeoffset", uuid: "uniqueidentifier"])
        person.columns[3].setDefaultValue(new DatabaseFunction("sysdatetimeoffset()"))
        person.columns[4].setDefaultValue(new DatabaseFunction("newsequentialid()")).setDefaultValueConstraintName("DF_person_uuid")
        return person
    }

    @Unroll
    def "a table is shared through properties in #format"() {
        given:
        def file = new File(folder, "changelog.$format")

        when:
        writer("mssql", "mssql", ["postgresql", "mysql"], [person(), table("other", [name: "nvarchar(7)"])]).print(file.path)

        then:
        read(file, "mysql").changeSets*.id == ["table-other", "table-person"]
        file.text.contains('${nvarchar}(50)') && file.text.contains('${nvarchar}(200)')
        columnTypes(file, "table-person", "mssql") == [name: "nvarchar(50)", title: "nvarchar(200)", note: "ntext", born: "datetimeoffset", uuid: "uniqueidentifier"]
        columnTypes(file, "table-person", "postgresql") == [name: "varchar(50)", title: "varchar(200)", note: "ntext", born: "timestamp with time zone", uuid: "uniqueidentifier"]
        columnTypes(file, "table-person", "mysql") == [name: "varchar(50)", title: "varchar(200)", note: "ntext", born: "timestamp(6)", uuid: "uniqueidentifier"]
        ["mssql", "postgresql", "mysql"].collect { read(file, it).changeSets[1].changes[0].columns[3..4]*.defaultValueComputed*.value } ==
                [["sysdatetimeoffset()", "newsequentialid()"], ["current_timestamp(6)", "gen_random_uuid()"], ["current_timestamp(6)", "(uuid())"]]

        where:
        format << ["xml", "yaml", "json"]
    }

    def "a changelog for one database has no properties"() {
        given:
        def file = new File(folder, "changelog.xml")

        when:
        writer("mssql", "mysql", [], [person()]).print(file.path)

        then:
        !file.text.contains('${') && !file.text.contains("<property")
        columnTypes(file, "table-person", "mysql").subMap(["name", "born"]) == [name: "varchar(50)", born: "timestamp(6)"]
    }

    @Unroll
    def "adding to a #format changelog keeps to the properties it has"() {
        given: "a property of the same name with another meaning, and one that is only right for some databases"
        def file = new File(folder, "changelog.$format")
        file.text = existing
        def write = { writer("mssql", "mssql", ["postgresql", "mysql"], [person()]).print(file.path) }

        when:
        write()
        def once = file.text
        write()

        then:
        file.text == once
        read(file, "mysql").changeSets*.id == ["old", "table-person"]
        columnTypes(file, "old", "postgresql") == [a: "text"]
        columnTypes(file, "table-person", "mssql").subMap(["name", "born"]) == [name: "nvarchar(50)", born: "datetimeoffset"]
        columnTypes(file, "table-person", "postgresql").subMap(["name", "born"]) == [name: "varchar(50)", born: "timestamp with time zone"]
        columnTypes(file, "table-person", "mysql").subMap(["name", "born"]) == [name: "varchar(50)", born: "timestamp(6)"]

        where:
        format | existing
        "xml"  | """<?xml version="1.0" encoding="UTF-8"?>
<databaseChangeLog xmlns="http://www.liquibase.org/xml/ns/dbchangelog" xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance"
                   xsi:schemaLocation="http://www.liquibase.org/xml/ns/dbchangelog http://www.liquibase.org/xml/ns/dbchangelog/dbchangelog-latest.xsd">
    <!-- a <property/> in a comment -->
    <removeChangeSetProperty change="createTable" dbms="oracle" remove="tablespace"/>
    <property name="nvarchar" value="text"/>
    <property name="datetimeoffset" value="datetimeoffset" dbms="mssql"/>
    <preConditions><or><dbms type="mssql"/><dbms type="mysql"/><dbms type="postgresql"/></or></preConditions>
    <changeSet id="old" author="me"><createTable tableName="old"><column name="a" type="\${nvarchar}"/></createTable></changeSet>
</databaseChangeLog>
"""
        "yaml" | """databaseChangeLog:
- property: {name: nvarchar, value: text}
- property: {name: datetimeoffset, value: datetimeoffset, dbms: mssql}
- changeSet:
    id: old
    author: me
    changes:
    - createTable: {tableName: old, columns: [{column: {name: a, type: "\${nvarchar}"}}]}
"""
        "json" | """{"databaseChangeLog": [{"property": {"name": "nvarchar", "value": "text"}}, {"property": {"name": "datetimeoffset", "value": "datetimeoffset", "dbms": "mssql"}},
{"changeSet": {"id": "old", "author": "me", "changes": [{"createTable": {"tableName": "old", "columns": [{"column": {"name": "a", "type": "\${nvarchar}"}}]}}]}}]}"""
    }

    def "generating again leaves properties in hand-written SQL as they are"() {
        given:
        def file = new File(folder, "changelog.xml")
        def write = { writer("mssql", "mssql", ["postgresql", "mysql"], [person(), trigger("person")]).print(file.path, true) }
        write()
        def sql = 'SELECT CAST(1 AS ${nvarchar}(5)), ${mine}, ${plain}'
        file.text = file.text.replaceFirst(/(?s)<stop>.*?<\/stop>/, java.util.regex.Matcher.quoteReplacement("<sql>$sql</sql>"))
                .replaceFirst("<property", '<property name="mine" value="2" dbms="postgresql,mysql"/><property name="plain" value="3"/><property')

        when:
        write()

        then:
        file.text.contains('SELECT CAST(1 AS ${nvarchar}(5)), ${mine}, 3')
        ["postgresql", "mysql"].any { name -> read(file, name).changeSets.any { it.changes.any { it instanceof RawSQLChange && it.sql == "SELECT CAST(1 AS varchar(5)), 2, 3" } } }
        file.text.count('name="nvarchar"') == 2
        !file.text.contains('name="plain"')
    }

    def "a sequence is left out on MySQL"() {
        when:
        def changeSets = generate("postgresql", "postgresql", ["mssql", "mysql"], [new Sequence().setName("order_no").setSchema(SCHEMA)])

        then:
        changeSets*.id == ["sequence-order_no"]
        changeSets[0].dbmsSet == ["postgresql", "mssql"] as Set
    }

    def "a copy of a change is the same"() {
        given:
        def change = new AddForeignKeyConstraintChange(baseTableName: "a", baseColumnNames: "x", referencedTableName: "b", referencedColumnNames: "y",
                constraintName: "fk", deferrable: true, onDelete: "CASCADE", validate: false)
        def created = new CreateTableChange(tableName: "a", remarks: "it's")
        created.addColumn(new liquibase.change.ColumnConfig(name: "x", type: "int", defaultValueComputed: new liquibase.statement.DatabaseFunction("now()"),
                constraints: new liquibase.change.ConstraintsConfig(nullable: false, primaryKey: true)))

        expect:
        [change, created].every { new StringChangeLogSerializer().serialize(TargetDatabasePlanner.copy(it), false) == new StringChangeLogSerializer().serialize(it, false) }
    }
}
