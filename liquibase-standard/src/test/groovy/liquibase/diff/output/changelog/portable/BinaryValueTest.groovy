package liquibase.diff.output.changelog.portable

import liquibase.database.core.H2Database
import liquibase.statement.DatabaseFunction
import spock.lang.Specification
import spock.lang.Unroll

class BinaryValueTest extends Specification {

    @Unroll
    def "#bytes is written for #name as #expected, and can be converted from any other"() {
        given:
        def databases = TargetDatabases.include([], ["mssql", "postgresql", "mysql"])
        def database = databases.find { it.shortName == name }
        def value = bytes as byte[]

        expect:
        BinaryValue.of(value, database).value == expected
        databases.every { BinaryValue.isBinary(BinaryValue.of(value, it)) && BinaryValue.convert(BinaryValue.of(value, it), database).value == expected }

        where:
        bytes      | name         | expected
        [0, -1, 7] | "mssql"      | "0x00ff07"
        [0, -1, 7] | "mysql"      | "0x00ff07"
        [0, -1, 7] | "postgresql" | "decode('00ff07', 'hex')"
        []         | "mssql"      | "0x"
        []         | "mysql"      | "x''"
        []         | "postgresql" | "decode('', 'hex')"
    }

    def "nothing else is taken for binary data"() {
        expect:
        BinaryValue.of([1] as byte[], new H2Database()) == null
        [null, "0x01", 1, new DatabaseFunction("now()"), new DatabaseFunction("0x01 + 1")].every { !BinaryValue.isBinary(it) }
    }
}
