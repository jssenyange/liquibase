package liquibase.util

import liquibase.database.core.MSSQLDatabase
import liquibase.database.core.MySQLDatabase
import liquibase.database.core.PostgresDatabase
import spock.lang.Specification
import spock.lang.Unroll

class CreateStatementTest extends Specification {

    @Unroll
    def "names are replaced in #sql"() {
        expect:
        CreateStatement.parse(sql, database).withNames("N", "T") == expected

        where:
        database               | sql                                                                                  | expected
        new MSSQLDatabase()    | "-- create procedure x\n/* function y */ CREATE  PROCEDURE [dbo].[a]]b] @x int AS x" | "-- create procedure x\n/* function y */ CREATE  PROCEDURE N @x int AS x"
        new MSSQLDatabase()    | "create or alter trigger dbo . t on [dbo].[my table] after insert as select 1"       | "create or alter trigger N on T after insert as select 1"
        new PostgresDatabase() | "CREATE OR REPLACE FUNCTION public.\"F\"(a integer[]) RETURNS x"                     | "CREATE OR REPLACE FUNCTION N(a integer[]) RETURNS x"
        new PostgresDatabase() | "CREATE TRIGGER t AFTER UPDATE OF a, b ON city FOR EACH ROW EXECUTE FUNCTION f()"    | "CREATE TRIGGER N AFTER UPDATE OF a, b ON T FOR EACH ROW EXECUTE FUNCTION f()"
        new MySQLDatabase()    | "CREATE TRIGGER `t` BEFORE INSERT ON `on` FOR EACH ROW SET @a = 'b'"                 | "CREATE TRIGGER N BEFORE INSERT ON T FOR EACH ROW SET @a = 'b'"
        new MySQLDatabase()    | "CREATE PROCEDURE `add``x`()\nBEGIN END"                                             | "CREATE PROCEDURE N()\nBEGIN END"
        new MySQLDatabase()    | "something else"                                                                     | "something else"
    }

    def "comments and literals are not taken for code"() {
        expect:
        SqlTokens.of(sql, database)*.text == expected

        where:
        database               | sql                                     | expected
        new MySQLDatabase()    | "a 'it\\'s' # b\n -- c\n d"             | ["a", "'it\\'s'", "d"]
        new PostgresDatabase() | "a 'x\\' E'y\\'z' /* 1 /* 2 */ 3 */ \$b\$c\$b\$" | ["a", "'x\\'", "E", "'y\\'z'", "\$", "b", "\$", "c", "\$", "b", "\$"]
        new MSSQLDatabase()    | "@a [b c].\"d\"\"e\" 'x''y'"            | ["@a", "b c", ".", "d\"e", "'x''y'"]
    }
}
