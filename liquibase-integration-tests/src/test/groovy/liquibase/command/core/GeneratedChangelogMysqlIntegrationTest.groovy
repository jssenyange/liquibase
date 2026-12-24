package liquibase.command.core

import liquibase.extension.testing.testsystem.DatabaseTestSystem
import liquibase.extension.testing.testsystem.spock.LiquibaseIntegrationTest
import spock.lang.Shared

import java.sql.DriverManager

@LiquibaseIntegrationTest
class GeneratedChangelogMysqlIntegrationTest extends AbstractGeneratedChangelogTest {

    @Shared
    DatabaseTestSystem system = testSystem("mysql")

    @Override
    DatabaseTestSystem getDb() {
        return system
    }

    @Override
    String getDatabaseName() {
        return "mysql"
    }

    @Override
    List<String> getSetupStatements() {
        return [
                "CREATE TABLE `OrderLine` (`lineNo` INT NOT NULL PRIMARY KEY, `order` VARCHAR(10))",
                "INSERT INTO `OrderLine` VALUES (7, 'seven')",
                "CREATE TABLE country (code CHAR(2) NOT NULL PRIMARY KEY, name VARCHAR(100) NOT NULL UNIQUE, note TEXT)",
                "CREATE TABLE city (id INT AUTO_INCREMENT PRIMARY KEY, country_code CHAR(2) NOT NULL, name VARCHAR(100) NOT NULL DEFAULT 'x', CONSTRAINT fk_city_country FOREIGN KEY (country_code) REFERENCES country(code))",
                "CREATE TABLE log (message VARCHAR(100), weight DOUBLE)",
                "CREATE INDEX ix_city_name ON city (name)",
                "CREATE VIEW v_city AS SELECT c.name AS city, k.name AS country FROM city c JOIN country k ON k.code = c.country_code",
                "INSERT INTO country (code, name, note) VALUES ('UG', 'Uganda', 'It''s \"Kampala\";\nline two')",
                "INSERT INTO country (code, name, note) VALUES ('KE', 'Kenya', NULL)",
                "INSERT INTO country (code, name, note) VALUES ('CI', 'C\u00f4te d''Ivoire', 'x')",
                "INSERT INTO city (country_code, name) VALUES ('UG', 'Kampala')",
                "INSERT INTO city (country_code, name) VALUES ('KE', 'Nairobi')",
                "INSERT INTO log (message, weight) VALUES ('a', 1.5)",
                "INSERT INTO log (message, weight) VALUES ('a', 1.5)",
                "INSERT INTO log (message, weight) VALUES ('b', NULL)",
                "CREATE TABLE setting (id BINARY(4) NOT NULL PRIMARY KEY, parent BINARY(4), code VARCHAR(20), active BIT(1) NOT NULL, flags BIT(8), content BLOB, happened TIMESTAMP(6) NULL)",
                "ALTER TABLE setting ADD CONSTRAINT fk_setting_parent FOREIGN KEY (parent) REFERENCES setting (id)",
                "INSERT INTO setting VALUES (0x01000000, NULL, 'a', 1, 129, 0x00FF, '2024-01-02 03:04:05.123456'), (0x02000000, 0x01000000, 'a', 0, NULL, '', NULL), (0x03000000, 0x01000000, 'a', 0, 0, NULL, NULL)",
        ]
    }

    @Override
    protected void prepare() {
        admin("SET GLOBAL log_bin_trust_function_creators = 1", "GRANT ALL PRIVILEGES ON ${OTHER}.* TO '${db.getUsername()}'@'%'")
    }

    @Override
    protected void admin(String... statements) {
        DriverManager.getConnection(db.getConnectionUrl(), "root", db.getPassword()).withCloseable { connection ->
            statements.each { connection.createStatement().execute(it) }
        }
    }

    @Override
    List<String> getLogicStatements() {
        return [
                """CREATE TABLE audit (message VARCHAR(100))""",
                """CREATE TABLE contact (id INT PRIMARY KEY, number VARCHAR(20), tag VARCHAR(20) DEFAULT (CONCAT('n', 'ew')), feels ENUM('sad', 'it''s ok', 'happy') DEFAULT 'happy')""",
                """INSERT INTO contact (id) VALUES (1)""",
                """CREATE FUNCTION city_label(name VARCHAR(100)) RETURNS VARCHAR(200) DETERMINISTIC
BEGIN
  -- it's a label; nothing more
  RETURN CONCAT('City: ', name);
END""",
                """CREATE VIEW v_label AS SELECT city_label(name) AS label FROM city""",
                """CREATE VIEW a_label AS SELECT label FROM v_label""",
                """ALTER TABLE city ADD CONSTRAINT ck_city_name CHECK (name <> '')""",
                """ALTER TABLE city ADD CONSTRAINT ck_off CHECK (name <> 'Kampala\\'s') NOT ENFORCED""",
                """CREATE PROCEDURE add_city(IN new_name VARCHAR(100))
BEGIN
  -- the caller's name;
  INSERT INTO city (country_code, name) VALUES ('KE', new_name);
END""",
                """CREATE TRIGGER z_first BEFORE INSERT ON city FOR EACH ROW BEGIN SET @label = NEW.name; END""",
                """CREATE TRIGGER a_second BEFORE INSERT ON city FOR EACH ROW BEGIN INSERT INTO audit VALUES (@label); SET @label = NULL; END""",
        ]
    }

    @Override
    List<String> getChangeStatements() {
        return [
                """ALTER TABLE city ADD COLUMN size INT DEFAULT 3""",
                """CREATE FUNCTION add_new(value VARCHAR(90)) RETURNS VARCHAR(100) DETERMINISTIC RETURN CONCAT('new ', value)""",
                """CREATE VIEW v_new AS SELECT add_new(name) AS label, size FROM city""",
                """DROP FUNCTION city_label""",
                """CREATE FUNCTION city_label(name VARCHAR(100)) RETURNS VARCHAR(200) DETERMINISTIC RETURN CONCAT('Town: ', name)""",
                """CREATE OR REPLACE VIEW v_city AS SELECT c.size, c.name AS city FROM city c""",
                """CREATE TRIGGER trg_new AFTER INSERT ON country FOR EACH ROW BEGIN INSERT INTO audit VALUES (add_new(NEW.name)); END""",
                """DROP TRIGGER z_first""",
                """CREATE TRIGGER z_first BEFORE INSERT ON city FOR EACH ROW PRECEDES a_second BEGIN SET @label = CONCAT(NEW.name, '!'); END""",
                """ALTER TABLE city DROP CHECK ck_city_name""",
                """ALTER TABLE city ADD CONSTRAINT ck_city_name CHECK (name <> '' AND name <> 'x')""",
                """DROP PROCEDURE add_city""",
                """CREATE PROCEDURE add_city(IN new_name VARCHAR(90)) INSERT INTO city (country_code, name) VALUES ('KE', new_name)""",
        ]
    }

    @Override
    List<String> getExtraStatements() {
        return [
                """CREATE TABLE extra_table (id INT PRIMARY KEY)""",
                """CREATE FUNCTION extra() RETURNS INT DETERMINISTIC RETURN 1""",
                """CREATE VIEW v_extra AS SELECT extra() AS id FROM extra_table""",
                """CREATE TRIGGER trg_extra BEFORE INSERT ON city FOR EACH ROW SET NEW.name = 'must not fire'""",
                """CREATE PROCEDURE extra_proc() SELECT 1""",
                """ALTER TABLE country ADD CONSTRAINT ck_extra CHECK (code <> 'XX')""",
        ]
    }

    @Override
    List<String> getCleanUpStatements() {
        return [
                """DROP PROCEDURE IF EXISTS add_city""",
                """DROP FUNCTION IF EXISTS city_label""",
                """DROP FUNCTION IF EXISTS add_new""",
                """DROP FUNCTION IF EXISTS extra""",
                """DROP PROCEDURE IF EXISTS extra_proc""",
        ]
    }

    @Override
    String callAddCity(String name) {
        return "CALL add_city('$name')"
    }

    @Override
    List<String> getTenantTriggers() {
        return ["""CREATE TRIGGER trg_grant AFTER INSERT ON access_grant FOR EACH ROW BEGIN
                    IF NOT EXISTS (SELECT 1 FROM subscription s JOIN access_role r ON r.tenant_id = s.tenant_id WHERE r.uuid = NEW.role_uuid) THEN
                        SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'no subscription'; END IF; END""",
                """CREATE TRIGGER trg_unit AFTER INSERT ON unit FOR EACH ROW BEGIN IF NEW.tenant_id IS NOT NULL THEN
                    INSERT INTO unit_tree (uuid, tenant_id, ancestor, descendant) VALUES (UUID(), NEW.tenant_id, NEW.uuid, NEW.uuid); END IF; END"""]
    }
}
