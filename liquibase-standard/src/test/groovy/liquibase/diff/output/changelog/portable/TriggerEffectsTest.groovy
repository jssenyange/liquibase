package liquibase.diff.output.changelog.portable

import liquibase.database.core.MSSQLDatabase
import liquibase.database.core.MySQLDatabase
import liquibase.database.core.PostgresDatabase
import liquibase.structure.core.Function
import liquibase.structure.core.StoredProcedure
import liquibase.structure.core.Trigger
import spock.lang.Specification
import spock.lang.Unroll

class TriggerEffectsTest extends Specification {

    static final Set<String> TABLES = ["grant", "role", "plan", "tree", "log"] as Set

    static Trigger trigger(String body, String table = "Grant") {
        return new Trigger(name: "trg").setTableName(table).setBody(body) as Trigger
    }

    static TriggerEffects effects(database, Object... logic) {
        return new TriggerEffects(logic.toList(), TABLES, database)
    }

    def "what a trigger checks comes first"() {
        when:
        def effects = effects(new MSSQLDatabase(), trigger("CREATE TRIGGER trg ON [Grant] AFTER INSERT AS IF NOT EXISTS (SELECT 1 FROM [dbo].[Role] JOIN Plan ON 1 = 1) THROW 50000, 'a tree', 1 -- log"))

        then:
        effects.neededFirst("grant") == ["plan", "role"] as Set
        effects.neededFirst("role").empty
        !effects.isFilledByTrigger("role")
    }

    def "a table that a trigger adds rows to comes after the one with the trigger"() {
        when:
        def effects = effects(new MySQLDatabase(), trigger("CREATE TRIGGER trg AFTER INSERT ON `grant` FOR EACH ROW INSERT INTO `db`.`tree` SELECT id FROM role"))

        then:
        effects.isFilledByTrigger("tree")
        effects.neededFirst("tree") == ["grant"] as Set
        effects.neededFirst("grant").empty
    }

    def "routines are followed, also overloaded ones and ones that call each other"() {
        given:
        def function = new Function(name: "check_grant(integer)").setFunctionName("check_grant").setArguments("integer").setBody("CREATE FUNCTION check_grant(integer) AS \$\$ BEGIN PERFORM other(); RAISE EXCEPTION 'no'; END \$\$")
        def other = new StoredProcedure(name: "other").setBody("CREATE PROCEDURE other() AS \$\$ BEGIN SELECT 1 FROM plan; CALL check_grant(1); END \$\$")

        expect:
        effects(new PostgresDatabase(), trigger("CREATE TRIGGER trg BEFORE INSERT ON grant EXECUTE FUNCTION check_grant()"), function, other).neededFirst("grant") == ["plan"] as Set
    }

    @Unroll
    def "a trigger that doesn't react to new rows doesn't matter: #body"() {
        expect:
        effects(new MSSQLDatabase(), trigger(body).setDisabled(disabled)).neededFirst("grant").empty

        where:
        body                                                                                               | disabled
        "CREATE TRIGGER trg ON [Grant] AFTER DELETE AS INSERT INTO log SELECT 1 FROM role; THROW 1, 'a', 1" | false
        "CREATE TRIGGER trg ON [Grant] AFTER INSERT AS SELECT 1 FROM role; THROW 1, 'a', 1"                 | true
        "CREATE TRIGGER trg ON [Grant] AFTER INSERT AS SELECT 1 FROM role"                                 | false
    }
}
