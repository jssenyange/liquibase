package liquibase.diff.output.changelog.portable

import liquibase.diff.output.changelog.portable.PortableTypes.Kind
import liquibase.diff.output.changelog.portable.PortableTypes.Type
import spock.lang.Specification
import spock.lang.Unroll

class PortableDefaultsTest extends Specification {

    @Unroll
    def "#sql for a #kind column"() {
        given:
        def type = new Type(kind, size, null)

        expect:
        PortableDefaults.convert(sql, type, PortableTypesTest.database("mssql")) == mssql
        PortableDefaults.convert(sql, type, PortableTypesTest.database("mysql")) == mysql
        PortableDefaults.convert(sql, type, PortableTypesTest.database("postgresql")) == postgresql

        where:
        sql                   | kind                | size | mssql                  | mysql                  | postgresql
        "getdate()"           | Kind.DATETIME       | 3    | "current_timestamp(3)" | "current_timestamp(3)" | "current_timestamp(3)"
        "(getdate())"         | Kind.DATE           | null | "getdate()"            | "(curdate())"          | "CURRENT_DATE"
        "now()"               | Kind.ZONED_DATETIME | 6    | "sysdatetimeoffset()"  | "current_timestamp(6)" | "current_timestamp(6)"
        "sysutcdatetime()"    | Kind.DATETIME       | 3    | "sysutcdatetime()"     | "(utc_timestamp(3))"   | "(now() AT TIME ZONE 'utc')"
        "newid()"             | Kind.UUID           | null | "newid()"              | "(uuid())"             | "gen_random_uuid()"
        "gen_random_uuid()"   | Kind.UUID           | null | "newid()"              | "(uuid())"             | "gen_random_uuid()"
        "dbo.my_function()"   | Kind.INTEGER        | null | null                   | null                   | null
    }
}
