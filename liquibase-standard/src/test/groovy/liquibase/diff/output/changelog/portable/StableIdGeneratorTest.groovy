package liquibase.diff.output.changelog.portable

import liquibase.change.AddColumnConfig
import liquibase.change.core.*
import liquibase.exception.UnexpectedLiquibaseException
import spock.lang.Specification
import spock.lang.Unroll

class StableIdGeneratorTest extends Specification {

    def ids = new StableIdGenerator()

    private String idFor(change) {
        return ids.idFor(ChangeTarget.of(change), [change])
    }

    @Unroll
    def "#expected"() {
        expect:
        idFor(change) == expected

        where:
        change                                                                                                                                                                 | expected
        new CreateTableChange(tableName: "orders")                                                                                                                             | "table-orders"
        new CreateTableChange(schemaName: "sales", tableName: "orders")                                                                                                        | "table-sales.orders"
        new CreateViewChange(viewName: "open_orders")                                                                                                                          | "view-open_orders"
        new CreateSequenceChange(sequenceName: "order_no")                                                                                                                     | "sequence-order_no"
        new CreateIndexChange(tableName: "orders", indexName: "ix_date", columns: [new AddColumnConfig(name: "date")])                                                         | "index-orders-ix_date"
        new AddPrimaryKeyChange(tableName: "orders", constraintName: "PK__orders__3213E83F", columnNames: "id")                                                                | "primarykey-orders"
        new AddUniqueConstraintChange(tableName: "orders", constraintName: "UQ__orders__A1", columnNames: "no, year")                                                          | "unique-orders-no-year"
        new AddForeignKeyConstraintChange(baseTableName: "orders", baseColumnNames: "customer_id", referencedTableName: "customer", constraintName: "FK__orders__custo__1A2B") | "foreignkey-orders-customer_id-customer"
        new AddColumnChange(tableName: "orders", columns: [new AddColumnConfig(name: "email")])                                                                                | "column-orders-email"
    }

    def "a change to an existing object gets an id for that particular change"() {
        when:
        def first = idFor(new ModifyDataTypeChange(tableName: "orders", columnName: "email", newDataType: "varchar(10)"))
        def second = idFor(new ModifyDataTypeChange(tableName: "orders", columnName: "email", newDataType: "varchar(20)"))

        then:
        first ==~ /modifydatatype-orders-email-[0-9a-f]{6}/
        second ==~ /modifydatatype-orders-email-[0-9a-f]{6}/
        first != second
        idFor(new DropTableChange(tableName: "orders")) ==~ /drop-table-orders-[0-9a-f]{6}/
    }

    def "rows are named after their key"() {
        given:
        def target = new ChangeTarget(ChangeTarget.Action.INSERT, ObjectKind.ROW).on("country")

        expect:
        ids.idForRow(target, ["UG"], "row 1", 1, null) == "data-country-UG"
        ids.idForRow(target, ["UG", "2"], "row 2", 1, null) == "data-country-UG-2"
        ids.idForRow(target, null, "row 3", 1, null) ==~ /data-country-row-[0-9a-f]{12}/
        ids.idForRow(target, null, "row 3", 2, null) ==~ /data-country-row-[0-9a-f]{12}-2/
    }

    def "keys that look alike still get different ids"() {
        given:
        def target = new ChangeTarget(ChangeTarget.Action.INSERT, ObjectKind.ROW).on("t")

        expect:
        [["a-b", "c"], ["a", "b-c"], ["a b"], ["a_b"], ["a/b"], ["x"], ["X"]].collect { ids.idForRow(target, it, it.toString(), 1, null) }.toSet().size() == 7
    }

    def "ids only hold characters every changelog format accepts, and fit in the tracking table"() {
        when:
        def id = idFor(new CreateTableChange(tableName: 'odd "name": ' + "x" * 300))

        then:
        id ==~ /[A-Za-z0-9_.-]+/
        id.length() <= 210
    }

    def "the same id is never given out twice"() {
        given:
        def change = new CreateTableChange(tableName: "orders")
        idFor(change)
        idFor(change)

        when:
        idFor(change)

        then:
        def e = thrown(UnexpectedLiquibaseException)
        e.message.contains("table-orders")
    }
}
