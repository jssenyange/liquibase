package liquibase.diff.output.changelog.portable

import liquibase.database.Database
import liquibase.structure.core.Column
import spock.lang.Specification
import spock.lang.Unroll

class PortableSqlTest extends Specification {

    static final Database MSSQL = PortableTypesTest.database("mssql")
    static final Database MYSQL = PortableTypesTest.database("mysql")
    static final Database POSTGRES = PortableTypesTest.database("postgresql")

    def names = new PortableSql.Names() {
        @Override
        String relation(String name) {
            return name.toLowerCase() in ["city", "country"] ? name.toLowerCase() : null
        }

        @Override
        List<Column> columns(String name) {
            return name.toLowerCase() in ["name", "code", "active", "size", "order"] ? [new Column(name.toLowerCase())] : []
        }

        @Override
        boolean isBoolean(Column column) {
            return column.name == "active"
        }

        @Override
        boolean isCharacter(Column column) {
            return column.name in ["name", "code"]
        }

        @Override
        boolean isOwnSchema(String name) {
            return name.equalsIgnoreCase("dbo")
        }
    }

    @Unroll
    def "converts #sql from #source.shortName to #target.shortName"() {
        expect:
        PortableSql.convert(sql, source, target, names) == expected

        where:
        source   | target   | sql                                                            | expected
        MSSQL    | POSTGRES | "([size]>(0))"                                                 | "(size>0)"
        MSSQL    | POSTGRES | "([active]=(1))"                                               | "(active=TRUE)"
        MSSQL    | MYSQL    | "SELECT c.name FROM dbo.city c WHERE c.size > 1"               | "SELECT c.name FROM city c WHERE c.size > 1"
        POSTGRES | MSSQL    | "((name)::text ~~ '%@%'::text)"                                | "((name) LIKE '%@%')"
        POSTGRES | MSSQL    | "active"                                                       | "active = 1"
        POSTGRES | MSSQL    | "(NOT active) AND size > 1"                                    | "(NOT active = 1) AND size > 1"
        POSTGRES | MSSQL    | "(active) OR active = true"                                    | "(active = 1) OR active = 1"
        POSTGRES | MSSQL    | "coalesce(active, false)"                                      | null
        MYSQL    | POSTGRES | "(`name` <> _utf8mb4'x')"                                      | "(name <> 'x')"
        MYSQL    | MSSQL    | "SELECT `name` FROM `city`"                                    | "SELECT name FROM city"
    }

    @Unroll
    def "leaves #sql from #source.shortName to be written by hand"() {
        expect:
        PortableSql.convert(sql, source, target, names) == null

        where:
        source   | target   | sql
        MSSQL    | POSTGRES | "(len([name])>(0))"
        MSSQL    | POSTGRES | "SELECT TOP 5 name FROM city"
        MSSQL    | MYSQL    | "SELECT name + code FROM city"
        MSSQL    | MYSQL    | "SELECT total = size FROM city"
        MSSQL    | MYSQL    | "SELECT name FROM unknown"
        MSSQL    | MYSQL    | "(size / 2 > 1)"
        POSTGRES | MYSQL    | "(count(size))::text = '1'"
        POSTGRES | MYSQL    | "(size)::text = '1'"
        POSTGRES | MYSQL    | "name || code = 'x'"
        POSTGRES | MYSQL    | "name ~ '^a'"
        MYSQL    | POSTGRES | "ifnull(`name`,'x') = 'x'"
        MYSQL    | POSTGRES | "`name` = 'a\\\\b'"
    }
}
