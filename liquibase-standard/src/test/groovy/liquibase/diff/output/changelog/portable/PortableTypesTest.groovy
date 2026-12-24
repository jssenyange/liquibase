package liquibase.diff.output.changelog.portable

import liquibase.database.Database
import liquibase.structure.core.DataType
import liquibase.structure.core.UserDefinedType
import spock.lang.Specification
import spock.lang.Unroll

class PortableTypesTest extends Specification {

    static final List<Database> ALL = TargetDatabases.include([], ["mssql", "mysql", "postgresql"])

    static Database database(String name) {
        return ALL.find { it.shortName == name }
    }

    @Unroll
    def "#source #type becomes #mssql, #mysql and #postgresql"() {
        given:
        def types = new PortableTypes(database(source), [:])
        def expected = [mssql: mssql, mysql: mysql, postgresql: postgresql]

        expect:
        ALL.findAll { it.shortName != source }.every {
            types.forDatabase(new DataType(type), it, false) == expected[it.shortName]
        }

        where:
        source       | type                       | mssql               | mysql              | postgresql
        "mssql"      | "bit"                      | null                | "bit(1)"           | "boolean"
        "mssql"      | "tinyint"                  | null                | "tinyint unsigned" | "smallint"
        "mssql"      | "money"                    | null                | "decimal(19, 4)"   | "numeric(19, 4)"
        "mssql"      | "nvarchar(50)"             | null                | "varchar(50)"      | "varchar(50)"
        "mssql"      | "nvarchar(max)"            | null                | "longtext"         | "text"
        "mssql"      | "varbinary(max)"           | null                | "longblob"         | "bytea"
        "mssql"      | "datetime"                 | null                | "datetime(3)"      | "timestamp(3) without time zone"
        "mssql"      | "datetime2(7)"             | null                | "datetime(6)"      | "timestamp without time zone"
        "mssql"      | "datetimeoffset(3)"        | null                | "timestamp(3)"     | "timestamp(3) with time zone"
        "mssql"      | "uniqueidentifier"         | null                | "char(36)"         | "uuid"
        "mssql"      | "rowversion"               | null                | "binary(8)"        | "bytea"
        "mssql"      | "hierarchyid"              | null                | "longtext"         | "text"
        "mysql"      | "tinyint(1)"               | "bit"               | null               | "boolean"
        "mysql"      | "bigint unsigned"          | "decimal(20, 0)"    | null               | "numeric(20, 0)"
        "mysql"      | "int unsigned"             | "bigint"            | null               | "bigint"
        "mysql"      | "varchar(50)"              | "nvarchar(50)"      | null               | "varchar(50)"
        "mysql"      | "longtext"                 | "nvarchar(max)"     | null               | "text"
        "mysql"      | "json"                     | "nvarchar(max)"     | null               | "jsonb"
        "mysql"      | "year"                     | "smallint"          | null               | "smallint"
        "mysql"      | "enum('S', 'it''s')"       | "nvarchar(4)"       | null               | "varchar(4)"
        "postgresql" | "boolean"                  | "bit"               | "bit(1)"           | null
        "postgresql" | "jsonb"                    | "nvarchar(max)"     | "json"             | null
        "postgresql" | "text[]"                   | "nvarchar(max)"     | "longtext"         | null
        "postgresql" | "inet"                     | "nvarchar(max)"     | "longtext"         | null
        "postgresql" | "timestamp with time zone" | "datetimeoffset(6)" | "timestamp(6)"     | null
        "postgresql" | "varchar(50)"              | "nvarchar(50)"      | "varchar(50)"      | null
        "postgresql" | "numeric"                  | "decimal(38, 10)"   | "decimal(65, 30)"  | null
        "postgresql" | "uuid"                     | "uniqueidentifier"  | "char(36)"         | null
    }

    def "text in a key is short enough to be one"() {
        given:
        def types = new PortableTypes(database("postgresql"), [:])

        expect:
        types.forDatabase(new DataType("text"), database("mysql"), true) == "varchar(255)"
        types.forDatabase(new DataType("text"), database("mssql"), true) == "nvarchar(255)"
    }

    def "custom data types become what is behind them, but an array of them is text"() {
        given:
        def mood = new UserDefinedType().setName("mood").setKind(UserDefinedType.Kind.ENUM).setValues(["sad", "happy"])
        def email = new UserDefinedType().setName("email").setKind(UserDefinedType.Kind.DOMAIN).setBaseType("character varying(100)")
        def address = new UserDefinedType().setName("address").setKind(UserDefinedType.Kind.COMPOSITE)
        def types = new PortableTypes(database("postgresql"), [mood: mood, email: email, address: address])

        expect:
        types.forDatabase(new DataType(type), database("mysql"), false) == mysql
        types.forDatabase(new DataType(type), database("mssql"), false) == mssql

        where:
        type      | mysql                  | mssql
        "mood"    | "enum('sad', 'happy')" | "nvarchar(5)"
        "email"   | "varchar(100)"         | "nvarchar(100)"
        "address" | "longtext"             | "nvarchar(max)"
        "mood[]"  | "longtext"             | "nvarchar(max)"
    }

    @Unroll
    def "#source #type is written as #expected for all databases"() {
        expect:
        new PortableTypes(database(source), [:]).forAll(new DataType(type), ALL, false) == expected

        where:
        source       | type           | expected
        "mssql"      | "int"          | "int"
        "mssql"      | "varchar(20)"  | "varchar(20)"
        // the character set of nvarchar on MySQL doesn't have every character
        "mssql"      | "nvarchar(20)" | null
        "mssql"      | "money"        | null
        "postgresql" | "date"         | "date"
    }
}
