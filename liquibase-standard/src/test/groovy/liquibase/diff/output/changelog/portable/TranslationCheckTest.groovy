package liquibase.diff.output.changelog.portable

import spock.lang.Specification
import spock.lang.Unroll

class TranslationCheckTest extends Specification {

    static String check(ObjectKind kind, String database, List<String> statements, boolean replaces = false) {
        def target = new ChangeTarget(replaces ? ChangeTarget.Action.REPLACE : ChangeTarget.Action.CREATE, kind).named("audit")
        if (kind in [ObjectKind.TRIGGER, ObjectKind.CHECK_CONSTRAINT]) {
            target.on("orders")
        }
        return TranslationCheck.findProblem(target, statements, PortableTypesTest.database(database), ["orders", "audit_log"] as Set)
    }

    @Unroll
    def "accepts #statements for #database"() {
        expect:
        check(kind, database, statements, replaces) == null

        where:
        kind                        | database     | replaces | statements
        ObjectKind.TRIGGER          | "postgresql" | false    | ["CREATE FUNCTION audit_fn() RETURNS trigger LANGUAGE plpgsql AS \$\$ BEGIN DELETE FROM x; RETURN NEW; END \$\$", "CREATE TRIGGER audit AFTER INSERT ON orders FOR EACH ROW EXECUTE FUNCTION audit_fn();"]
        ObjectKind.TRIGGER          | "mysql"      | false    | ["CREATE TRIGGER audit AFTER INSERT ON orders FOR EACH ROW BEGIN SET @a = 1; SET @b = 2; END", "CREATE TRIGGER audit_update AFTER UPDATE ON `orders` FOR EACH ROW SET @a = 1"]
        ObjectKind.TRIGGER          | "mssql"      | false    | ["CREATE OR ALTER TRIGGER dbo.audit ON dbo.orders AFTER INSERT AS BEGIN DELETE FROM x; SELECT 1; END"]
        ObjectKind.FUNCTION         | "mysql"      | true     | ["DROP FUNCTION IF EXISTS audit", "CREATE FUNCTION audit() RETURNS INT DETERMINISTIC RETURN 1"]
        ObjectKind.FUNCTION         | "postgresql" | false    | ["CREATE FUNCTION audit() RETURNS int LANGUAGE plpgsql AS \$body\$ BEGIN EXECUTE \$\$ DROP TABLE x; \$\$; RETURN 1; END; \$body\$ STABLE"]
        ObjectKind.FUNCTION         | "mysql"      | false    | ["/* ---- old ---- */ CREATE FUNCTION audit() RETURNS INT DETERMINISTIC -- one\nRETURN '--1'"]
        ObjectKind.PROCEDURE        | "mssql"      | false    | ["CREATE PROC audit AS SELECT 1"]
        ObjectKind.VIEW             | "postgresql" | false    | ["CREATE VIEW \"audit\" AS SELECT replace(name, 'DROP', '') FROM orders"]
        ObjectKind.TYPE             | "postgresql" | false    | ["CREATE DOMAIN audit AS integer CHECK (VALUE > 0)"]
        ObjectKind.CHECK_CONSTRAINT | "mysql"      | false    | ["ALTER TABLE orders ADD CONSTRAINT audit CHECK ((id > 0) AND (id < 9))"]
        ObjectKind.CHECK_CONSTRAINT | "postgresql" | true     | ["ALTER TABLE orders DROP CONSTRAINT IF EXISTS audit", "ALTER TABLE public.orders ADD CONSTRAINT audit CHECK (id > 0)"]
    }

    @Unroll
    def "refuses #statements for #database"() {
        expect:
        check(kind, database, statements) != null

        where:
        kind                        | database     | statements
        ObjectKind.VIEW             | "postgresql" | []
        ObjectKind.VIEW             | "postgresql" | [""]
        ObjectKind.VIEW             | "postgresql" | ["CREATE VIEW other AS SELECT 1"]
        ObjectKind.VIEW             | "postgresql" | ["CREATE VIEW secret.audit AS SELECT 1"]
        ObjectKind.VIEW             | "postgresql" | ["CREATE VIEW audit AS SELECT 1; DROP TABLE orders"]
        ObjectKind.VIEW             | "postgresql" | ["CREATE VIEW audit AS SELECT 1", "DROP TABLE orders"]
        ObjectKind.VIEW             | "postgresql" | ["CREATE VIEW audit AS SELECT 1", "GRANT ALL ON orders TO public"]
        ObjectKind.VIEW             | "postgresql" | ["DROP VIEW IF EXISTS audit", "CREATE VIEW audit AS SELECT 1"]
        ObjectKind.VIEW             | "postgresql" | ["CREATE FUNCTION audit() RETURNS int LANGUAGE sql AS 'SELECT 1'"]
        ObjectKind.TYPE             | "mssql"      | ["CREATE TYPE audit FROM int DROP TABLE orders"]
        ObjectKind.FUNCTION         | "postgresql" | ["CREATE FUNCTION audit() RETURNS int LANGUAGE sql AS 'SELECT 1'; DELETE FROM orders"]
        ObjectKind.FUNCTION         | "postgresql" | ["CREATE FUNCTION audit() RETURNS int LANGUAGE sql AS \$\$ SELECT 1 \$\$; DELETE FROM orders"]
        ObjectKind.FUNCTION         | "postgresql" | ["CREATE FUNCTION audit() RETURNS int LANGUAGE sql AS \$\$ SELECT 1; DELETE FROM orders"]
        // part of a name, not the start of a string
        ObjectKind.VIEW             | "postgresql" | ["CREATE VIEW audit AS SELECT 1 AS a\$b\$; DROP TABLE orders; SELECT 1 AS a\$b\$"]
        ObjectKind.VIEW             | "mysql"      | ["CREATE VIEW audit AS SELECT 1 /*!50000 INTO OUTFILE 'x' */"]
        ObjectKind.VIEW             | "mysql"      | ["CREATE VIEW audit AS SELECT 1 --1; DROP TABLE orders"]
        // exists already, so it isn't a helper
        ObjectKind.FUNCTION         | "postgresql" | ["CREATE OR REPLACE FUNCTION audit_log() RETURNS int LANGUAGE sql AS 'SELECT 1'", "CREATE FUNCTION audit() RETURNS int LANGUAGE sql AS 'SELECT 1'"]
        ObjectKind.FUNCTION         | "postgresql" | ["CREATE TABLE audit_x (id int)", "CREATE FUNCTION audit() RETURNS int LANGUAGE sql AS 'SELECT 1'"]
        ObjectKind.TRIGGER          | "mysql"      | ["CREATE TRIGGER audit AFTER INSERT ON customers FOR EACH ROW SET @a = 1"]
        ObjectKind.TRIGGER          | "mysql"      | ["CREATE TRIGGER audit AFTER INSERT ON orders FOR EACH ROW SET @a = 1; DROP TABLE orders"]
        ObjectKind.TRIGGER          | "mysql"      | ["DELIMITER //", "CREATE TRIGGER audit AFTER INSERT ON orders FOR EACH ROW SET @a = 1"]
        ObjectKind.PROCEDURE        | "mssql"      | ["CREATE PROCEDURE audit AS SELECT 1\nGO\nDROP TABLE orders"]
        ObjectKind.CHECK_CONSTRAINT | "mssql"      | ["ALTER TABLE orders ADD CONSTRAINT audit CHECK (id > 0) DROP TABLE orders"]
        ObjectKind.CHECK_CONSTRAINT | "mssql"      | ["ALTER TABLE orders ADD CONSTRAINT audit CHECK (id > 0), extra int"]
        ObjectKind.CHECK_CONSTRAINT | "mssql"      | ["ALTER TABLE orders DROP COLUMN id"]
        ObjectKind.CHECK_CONSTRAINT | "mssql"      | ["ALTER TABLE customers ADD CONSTRAINT audit CHECK (id > 0)"]
    }
}
