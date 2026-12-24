package liquibase.diff.output.changelog.portable

import liquibase.Scope
import liquibase.changelog.ChangeSet
import liquibase.diff.output.changelog.portable.DatabaseObjectTranslator.Request
import liquibase.diff.output.changelog.portable.DatabaseObjectTranslator.Translation
import liquibase.diff.output.changelog.portable.DatabaseObjectTranslator.TranslationException
import liquibase.exception.CommandValidationException
import liquibase.servicelocator.StandardServiceLocator
import liquibase.structure.core.StoredDatabaseLogic
import liquibase.structure.core.View

class ObjectTranslationsTest extends TargetDatabasePlannerTest {

    static final Set<ObjectKind> ALL_KINDS = ObjectTranslations.parseKinds("all")

    def requests = []

    /** @param answer gets the request and returns the statements, or throws */
    private List<ChangeSet> translate(List missing, Set<ObjectKind> kinds = ALL_KINDS, List<String> targets = ["postgresql"], Closure<List<String>> answer) {
        def translator = new DatabaseObjectTranslator() {
            @Override
            String getName() {
                return "Test"
            }

            @Override
            Translation translate(Request request, String model) {
                requests << request
                def statements = answer(request)
                return new Translation(statements, statements.isEmpty() ? ["Nothing like it."] : ["Runs per row."], "Test ($model)".toString())
            }
        }
        def locator = new StandardServiceLocator() {
            @Override
            <T> List<T> findInstances(Class<T> type) {
                return type == DatabaseObjectTranslator ? [translator] : super.findInstances(type)
            }
        }
        List<ChangeSet> result = null
        Scope.child([(Scope.Attr.serviceLocator.name()): locator], { result = generate("mssql", "mssql", targets, missing, [], kinds) } as Scope.ScopedRunner)
        return result
    }

    private static View view(String name, String query) {
        def view = new View(name: name, schema: SCHEMA, definition: query)
        view.addColumn(new liquibase.structure.core.Column("id").setRelation(view))
        return view
    }

    private static List<String> triggerFor(Request request) {
        return ["CREATE FUNCTION ${request.name()}_fn() RETURNS trigger LANGUAGE plpgsql AS \$\$ BEGIN RETURN NEW; END \$\$".toString(),
                "CREATE TRIGGER ${request.name()} AFTER INSERT ON ${request.table()} FOR EACH ROW EXECUTE FUNCTION ${request.name()}_fn()".toString()]
    }

    def "a draft takes the place of the placeholder and has to be reviewed"() {
        when:
        def changeSets = translate([trigger("prices"), table("prices", [amount: "money"])]) { triggerFor(it) }
        def drafted = changeSets.find { it.id == "trigger-prices-audit-postgresql" }

        then:
        drafted.changes*.sql == triggerFor(requests[0])
        drafted.changes.every { !it.isSplitStatements() }
        drafted.dbmsSet == ["postgresql"] as Set
        drafted.labels.toString() == "needs-review"
        drafted.comments ==~ /Source hash: \w+ - Translated from mssql by Test \(test-model\), review it before deploying. Differences: Runs per row\./
        drafted.preconditions.onSqlOutput.toString() == "IGNORE"
        changeSets.findAll { it.id != drafted.id }.every { it.labels == null || it.labels.isEmpty() }

        and: "it was told what the trigger uses, as it is on both databases"
        requests.size() == 1
        requests[0].sql().startsWith("CREATE TRIGGER audit ON prices")
        requests[0].uses()*.name() == ["prices"]
        requests[0].uses()[0].source().contains("money")
        requests[0].uses()[0].target().contains("numeric(19, 4)")
    }

    def "only the kinds that were asked for are sent"() {
        when:
        def changeSets = translate([trigger("prices"), table("prices", [amount: "money"])], ObjectTranslations.parseKinds("views, functions")) { triggerFor(it) }

        then:
        requests.isEmpty()
        ChangeSetPostProcessor.isPlaceholder(changeSets.last())
    }

    def "what can be converted is not sent"() {
        when:
        translate([table("numbers", [id: "int"]), view("v_numbers", "SELECT id FROM numbers")]) { [] }

        then:
        requests.isEmpty()
    }

    def "a view gets the draft of the one it uses, and comes after it"() {
        when:
        def changeSets = translate([table("numbers", [id: "int"]), view("a_last", "SELECT LEN(id) AS id FROM z_first"), view("z_first", "SELECT LEN(id) AS id FROM numbers")]) {
            ["CREATE VIEW ${it.name()} AS SELECT 1 AS id".toString()]
        }

        then:
        requests*.name() == ["z_first", "a_last"]
        requests[1].uses().find { it.name() == "z_first" }.target() == "CREATE VIEW z_first AS SELECT 1 AS id"
        changeSets*.id.findAll { it.endsWith("-postgresql") } == ["view-z_first-postgresql", "view-a_last-postgresql"]
        changeSets.every { !ChangeSetPostProcessor.isPlaceholder(it) }
    }

    def "a draft waits for what still has to be written"() {
        when:
        def changeSets = translate([table("numbers", [id: "int"]), view("a_last", "SELECT LEN(id) AS id FROM z_first"), view("z_first", "SELECT LEN(id) AS id FROM numbers"),
                                    view("m_other", "SELECT LEN(id) AS id FROM numbers")]) {
            it.name() == "z_first" ? [] : ["CREATE VIEW ${it.name()} AS SELECT 1 AS id".toString()]
        }

        then:
        changeSets*.id.findAll { it.endsWith("-postgresql") } == ["view-m_other-postgresql", "view-z_first-postgresql", "view-a_last-postgresql"]
        ChangeSetPostProcessor.isPlaceholder(changeSets.find { it.id == "view-z_first-postgresql" })
        !ChangeSetPostProcessor.isPlaceholder(changeSets.find { it.id == "view-a_last-postgresql" })
    }

    def "SQL that does something else is not used"() {
        when:
        def changeSets = translate([trigger("prices"), table("prices", [amount: "money"])]) { ["DROP TABLE prices"] + triggerFor(it) }

        then:
        ChangeSetPostProcessor.isPlaceholder(changeSets.last())
        changeSets.every { !it.changes.any { it.serializedObjectName == "sql" && it.sql.contains("DROP TABLE") } }
    }

    def "one failure is about one object, unless it would happen again"() {
        when:
        def changeSets = translate([table("numbers", [id: "int"]), view("a", "SELECT LEN(id) AS id FROM numbers"), view("b", "SELECT LEN(id) AS id FROM numbers")]) {
            throw new TranslationException("no", permanent, null)
        }

        then:
        requests.size() == sent
        changeSets.count { ChangeSetPostProcessor.isPlaceholder(it) } == 2

        where:
        permanent | sent
        false     | 2
        true      | 1
    }

    def "custom types are not sent for MySQL, which has none"() {
        given:
        def type = new liquibase.structure.core.UserDefinedType().setName("id_list").setKind(liquibase.structure.core.UserDefinedType.Kind.TABLE).setSchema(SCHEMA).setBody("AS TABLE (id int)")

        when:
        translate([type], ALL_KINDS, ["mysql", "postgresql"]) { ["CREATE TYPE id_list AS (id integer)"] }

        then:
        requests*.targetDatabase() == ["postgresql"]
    }

    def "names of kinds are checked"() {
        expect:
        ObjectTranslations.parseKinds(null).isEmpty()
        ObjectTranslations.parseKinds("Triggers, checks") == [ObjectKind.TRIGGER, ObjectKind.CHECK_CONSTRAINT] as Set

        when:
        ObjectTranslations.parseKinds("triggers,tables")

        then:
        thrown(CommandValidationException)
    }
}
