package liquibase.command.core

import liquibase.command.CommandScope
import liquibase.command.core.helpers.DbUrlConnectionArgumentsCommandStep
import liquibase.command.core.helpers.PreCompareCommandStep
import liquibase.extension.testing.testsystem.DatabaseTestSystem
import liquibase.extension.testing.testsystem.spock.LiquibaseIntegrationTest
import spock.lang.Shared

@LiquibaseIntegrationTest
class GeneratedChangelogMssqlIntegrationTest extends AbstractGeneratedChangelogTest {

    @Shared
    DatabaseTestSystem system = testSystem("mssql")

    @Override
    DatabaseTestSystem getDb() {
        return system
    }

    @Override
    String getDatabaseName() {
        return "mssql"
    }

    @Override
    List<String> getSetupStatements() {
        return [
                "CREATE TABLE [OrderLine] ([lineNo] INT NOT NULL PRIMARY KEY, [order] VARCHAR(10))",
                "INSERT INTO [OrderLine] VALUES (7, 'seven')",
                "CREATE TABLE country (code NCHAR(2) NOT NULL PRIMARY KEY, name NVARCHAR(100) NOT NULL UNIQUE, note NVARCHAR(MAX))",
                "CREATE TABLE city (id INT IDENTITY(1,1) NOT NULL PRIMARY KEY, country_code NCHAR(2) NOT NULL REFERENCES country(code), name NVARCHAR(100) NOT NULL DEFAULT 'x', changed ROWVERSION)",
                "CREATE TABLE log (message NVARCHAR(100), weight FLOAT)",
                "CREATE INDEX ix_city_name ON city (name)",
                "CREATE SEQUENCE order_no START WITH 5",
                "CREATE VIEW v_city AS SELECT c.name AS city, k.name AS country FROM city c JOIN country k ON k.code = c.country_code",
                "INSERT INTO country (code, name, note) VALUES ('UG', 'Uganda', 'It''s \"Kampala\";\nline two')",
                "INSERT INTO country (code, name, note) VALUES ('KE', 'Kenya', NULL)",
                "INSERT INTO country (code, name, note) VALUES ('CI', N'C\u00f4te d''Ivoire', 'x')",
                "INSERT INTO city (country_code, name) VALUES ('UG', 'Kampala')",
                "INSERT INTO city (country_code, name) VALUES ('KE', 'Nairobi')",
                "INSERT INTO log (message, weight) VALUES ('a', 1.5)",
                "INSERT INTO log (message, weight) VALUES ('a', 1.5)",
                "INSERT INTO log (message, weight) VALUES ('b', NULL)",
                "CREATE TABLE setting (id BINARY(4) NOT NULL PRIMARY KEY, parent BINARY(4), code NVARCHAR(20), active BIT NOT NULL, content VARBINARY(MAX), happened DATETIMEOFFSET, CONSTRAINT fk_setting_self FOREIGN KEY (id) REFERENCES setting (id))",
                "CREATE UNIQUE INDEX uq_setting_active ON setting (code) WHERE active = 1",
                "CREATE INDEX ix_setting_parent ON setting (parent DESC) INCLUDE (happened) WHERE parent IS NOT NULL",
                "ALTER TABLE setting ADD CONSTRAINT fk_setting_parent_with_a_name_that_is_longer_than_other_databases_allow FOREIGN KEY (parent) REFERENCES setting (id)",
                "INSERT INTO setting VALUES (0x01, NULL, 'a', 1, 0x00FF, '2024-01-02 03:04:05.1234567 +03:00'), (0x02, 0x01, 'a', 0, 0x, NULL), (0x03, 0x01, 'a', 0, NULL, NULL)",
                "ALTER TABLE setting WITH NOCHECK ADD CONSTRAINT fk_setting_off FOREIGN KEY (parent) REFERENCES setting (id)",
                "ALTER TABLE setting NOCHECK CONSTRAINT fk_setting_off",
        ]
    }

    @Override
    List<String> getLogicStatements() {
        return [
                """CREATE TABLE audit (message NVARCHAR(100))""",
                """CREATE TYPE phone FROM NVARCHAR(20) NOT NULL""",
                """CREATE TYPE id_list AS TABLE (id INT NOT NULL PRIMARY KEY, label NVARCHAR(10) DEFAULT 'x', CHECK (id > 0))""",
                """CREATE FUNCTION dbo.default_tag() RETURNS NVARCHAR(20) AS BEGIN RETURN 'new'; END""",
                """CREATE TABLE contact (id INT NOT NULL PRIMARY KEY, number phone, tag NVARCHAR(20) DEFAULT dbo.default_tag())""",
                """INSERT INTO contact (id, number) VALUES (1, '123')""",
                """CREATE FUNCTION dbo.city_label(@name NVARCHAR(100)) RETURNS NVARCHAR(200) AS
BEGIN
  -- it's a label; nothing more
  RETURN 'City: ' + @name;
END""",
                """CREATE VIEW v_label AS SELECT dbo.city_label(name) AS label FROM city""",
                """CREATE VIEW a_label AS SELECT label FROM v_label""",
                """ALTER TABLE city ADD CONSTRAINT ck_city_name CHECK (LEN(name) > 0)""",
                """ALTER TABLE city WITH NOCHECK ADD CONSTRAINT ck_off CHECK (name <> 'Kampala')""",
                """ALTER TABLE city NOCHECK CONSTRAINT ck_off""",
                """CREATE PROCEDURE dbo.add_city @name NVARCHAR(100), @ids id_list READONLY AS
BEGIN
  SET NOCOUNT ON; -- the caller's count
  INSERT INTO city (country_code, name) VALUES ('KE', @name);
END""",
                """CREATE TRIGGER dbo.trg_city ON dbo.city AFTER INSERT AS
BEGIN
  INSERT INTO audit (message) SELECT name FROM inserted;
END""",
                """CREATE TRIGGER trg_off ON city AFTER INSERT AS THROW 50000, 'must not fire', 1;""",
                """DISABLE TRIGGER trg_off ON city""",
        ]
    }

    @Override
    List<String> getChangeStatements() {
        return [
                """ALTER TABLE city ADD size INT DEFAULT 3""",
                """CREATE FUNCTION dbo.add_new(@value NVARCHAR(90)) RETURNS NVARCHAR(100) AS BEGIN RETURN 'new ' + @value; END""",
                """CREATE VIEW v_new AS SELECT dbo.add_new(name) AS label, size FROM city""",
                """ALTER FUNCTION dbo.city_label(@name NVARCHAR(100)) RETURNS NVARCHAR(200) AS BEGIN RETURN 'Town: ' + @name; END""",
                """ALTER VIEW v_city AS SELECT c.size, c.name AS city FROM city c""",
                """CREATE TRIGGER trg_new ON country AFTER INSERT AS
BEGIN
  INSERT INTO audit (message) SELECT dbo.add_new(name) FROM inserted;
END""",
                """ALTER TRIGGER dbo.trg_city ON dbo.city AFTER INSERT AS INSERT INTO audit (message) SELECT name + '!' FROM inserted;""",
                """ALTER TABLE city DROP CONSTRAINT ck_city_name""",
                """ALTER TABLE city ADD CONSTRAINT ck_city_name CHECK (LEN(name) > 0 AND name <> 'x')""",
                """ALTER PROCEDURE dbo.add_city @name NVARCHAR(100), @ids id_list READONLY AS INSERT INTO city (country_code, name) VALUES ('UG', @name);""",
        ]
    }

    @Override
    List<String> getExtraStatements() {
        return [
                """CREATE TABLE extra_table (id INT NOT NULL PRIMARY KEY)""",
                """CREATE TYPE extra_type FROM INT""",
                """CREATE FUNCTION dbo.extra(@kind extra_type) RETURNS TABLE AS RETURN SELECT id FROM extra_table""",
                """CREATE VIEW v_extra AS SELECT id FROM dbo.extra(1)""",
                """CREATE TRIGGER trg_extra ON city AFTER INSERT AS THROW 50000, 'must not fire', 1;""",
                """CREATE PROCEDURE extra_proc AS SELECT 1""",
                """ALTER TABLE country ADD CONSTRAINT ck_extra CHECK (code <> 'XX')""",
        ]
    }

    @Override
    List<String> getCleanUpStatements() {
        return [
                """DECLARE @s NVARCHAR(MAX) = ''; SELECT @s = @s + 'DROP ' + CASE type WHEN 'P' THEN 'PROCEDURE' WHEN 'V' THEN 'VIEW' ELSE 'FUNCTION' END + ' dbo.' + QUOTENAME(name) + ';' FROM sys.objects WHERE type IN ('P', 'V', 'FN', 'IF', 'TF') AND is_ms_shipped = 0 AND SCHEMA_NAME(schema_id) = 'dbo'; EXEC(@s)""",
                """DECLARE @s NVARCHAR(MAX) = ''; SELECT @s = @s + 'DROP TYPE dbo.' + QUOTENAME(name) + ';' FROM sys.types WHERE is_user_defined = 1 AND SCHEMA_NAME(schema_id) = 'dbo'; EXEC(@s)""",
        ]
    }

    @Override
    String callAddCity(String name) {
        return "EXEC add_city @name = '$name'"
    }

    @Override
    List<String> getTenantTriggers() {
        return ["""CREATE TRIGGER trg_grant ON access_grant AFTER INSERT AS BEGIN
                    IF EXISTS (SELECT 1 FROM inserted i JOIN access_role r ON r.uuid = i.role_uuid WHERE NOT EXISTS (SELECT 1 FROM subscription s WHERE s.tenant_id = r.tenant_id))
                        THROW 50000, 'no subscription', 1; END""",
                """CREATE TRIGGER trg_unit ON unit AFTER INSERT AS INSERT INTO unit_tree (uuid, tenant_id, ancestor, descendant) SELECT NEWID(), tenant_id, uuid, uuid FROM inserted WHERE tenant_id IS NOT NULL"""]
    }

    def "times with a time zone are written for the other databases, also without the tables"() {
        given:
        sql("CREATE TABLE event (id INT NOT NULL PRIMARY KEY, at DATETIMEOFFSET, note NVARCHAR(50))",
                "INSERT INTO event VALUES (1, '2024-01-02 03:04:05.1234567 +03:00', '2024-01-02 03:04:05.1234567 +03:00')")
        def file = "target/zoned-mssql.xml"
        CommandScope command = new CommandScope(GenerateChangelogCommandStep.COMMAND_NAME)
        command.addArgumentValue(DbUrlConnectionArgumentsCommandStep.URL_ARG, db.getConnectionUrl())
        command.addArgumentValue(DbUrlConnectionArgumentsCommandStep.USERNAME_ARG, db.getUsername())
        command.addArgumentValue(DbUrlConnectionArgumentsCommandStep.PASSWORD_ARG, db.getPassword())
        command.addArgumentValue(GenerateChangelogCommandStep.OVERWRITE_OUTPUT_FILE_ARG, true)
        command.addArgumentValue(GenerateChangelogCommandStep.CHANGELOG_FILE_ARG, file)
        command.addArgumentValue(GenerateChangelogCommandStep.TARGET_DATABASES_ARG, "mysql")
        command.addArgumentValue(PreCompareCommandStep.DIFF_TYPES_ARG, diffTypes)
        command.setOutput(new ByteArrayOutputStream())

        when:
        command.execute()
        def text = new File(file).text

        then:
        text.contains('name="at" value="2024-01-02 03:04:05.1234567+03:00"')
        text.contains('name="note" value="2024-01-02 03:04:05.1234567 +03:00"')

        cleanup:
        sql("DROP TABLE event")

        where:
        diffTypes << ["data", "tables,columns,data"]
    }
}
