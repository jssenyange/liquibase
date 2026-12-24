package liquibase.command.core

import groovy.xml.XmlSlurper
import liquibase.Scope
import liquibase.command.CommandScope
import liquibase.command.core.helpers.DbUrlConnectionArgumentsCommandStep
import liquibase.command.core.helpers.PreCompareCommandStep
import liquibase.command.core.helpers.ReferenceDbUrlConnectionCommandStep
import liquibase.command.util.CommandUtil
import liquibase.exception.CommandExecutionException
import liquibase.extension.testing.testsystem.DatabaseTestSystem
import liquibase.extension.testing.testsystem.TestSystemFactory
import spock.lang.Specification
import spock.lang.Unroll

import java.sql.DriverManager
import java.sql.SQLException

/**
 * Checks that a changelog generated from a database recreates it, can be run again without failing or adding anything,
 * and doesn't change when it is generated again.
 */
abstract class AbstractGeneratedChangelogTest extends Specification {

    static final String TYPES = "tables,columns,views,primarykeys,indexes,foreignkeys,sequences,uniqueconstraints,data," +
            "userdefinedtypes,functions,storedprocedures,triggers,checkconstraints"

    abstract DatabaseTestSystem getDb()

    abstract String getDatabaseName()

    /** Creates country(code, name, note), OrderLine(lineNo, order), city(id identity, country_code, name), log(message, weight), v_city. */
    abstract List<String> getSetupStatements()

    /**
     * Creates custom types and a function used by the table contact, a function city_label that the view v_label uses, a
     * procedure add_city, a check constraint ck_city_name, a trigger that writes each new city to audit(message), and a
     * trigger that is disabled.
     */
    abstract List<String> getLogicStatements()

    /** Allows creating functions, where that is restricted. */
    protected void prepare() {
    }

    /** Removes what drop-all leaves behind. */
    abstract List<String> getCleanUpStatements()

    /**
     * Brings the other database, which starts out the same, to a state where objects of every type were added and changed:
     * a view v_new, a trigger trg_new on country that writes 'new ' and the name to audit, a column city.size, a changed
     * city_label that returns 'Town: ' and the name, trg_city writing the name and '!', and ck_city_name also refusing 'x'.
     */
    abstract List<String> getChangeStatements()

    /** Creates objects of every type that the other database doesn't have, and a function named extra. */
    abstract List<String> getExtraStatements()

    /** Runs statements as a user that can create databases. */
    protected void admin(String... statements) {
        sql(statements)
    }

    /** Calls the procedure add_city to add a city in KE. */
    abstract String callAddCity(String name)

    static DatabaseTestSystem testSystem(String name) {
        return (DatabaseTestSystem) Scope.getCurrentScope().getSingleton(TestSystemFactory.class).getTestSystem(name)
    }

    protected void sql(String... statements) {
        def connection = db.getConnection()
        connection.autoCommit = true
        connection.createStatement().withCloseable { statement -> statements.each { statement.execute(it) } }
    }

    protected Object query(String select) {
        def connection = db.getConnection()
        connection.autoCommit = true
        connection.createStatement().withCloseable { statement ->
            def rs = statement.executeQuery(select)
            rs.next()
            return rs.getObject(1)
        }
    }

    /** MySQL table names are case-sensitive on Linux. */
    protected String getHistory() {
        return databaseName == "postgresql" ? "databasechangelog" : "DATABASECHANGELOG"
    }

    protected String quoted(String name) {
        return [mssql: "[$name]", mysql: "`$name`"].getOrDefault(databaseName, "\"$name\"")
    }

    protected int count(String table) {
        return query("SELECT COUNT(*) FROM $table") as int
    }

    /** Every value in the tables, except those that are assigned again when a row is inserted. */
    protected Map<String, List<String>> getContents() {
        def connection = db.getConnection()
        connection.autoCommit = true
        connection.createStatement().withCloseable { statement ->
            ["country", "city", "contact", "log", "kinds", "setting", quoted("OrderLine")].collectEntries { table ->
                def rows = []
                def rs = statement.executeQuery("SELECT * FROM $table")
                while (rs.next()) {
                    rows << (1..rs.metaData.columnCount).findAll { !(rs.metaData.getColumnName(it) in ["changed", "version"]) }
                            .collect { rs.metaData.getColumnName(it) + "=" + rs.getString(it) }.join("|")
                }
                [table, rows.sort()]
            }
        }
    }

    protected void generate(String file, String targetDatabases = null, String translateObjects = null) {
        CommandScope command = new CommandScope(GenerateChangelogCommandStep.COMMAND_NAME)
        command.addArgumentValue(DbUrlConnectionArgumentsCommandStep.URL_ARG, db.getConnectionUrl())
        command.addArgumentValue(DbUrlConnectionArgumentsCommandStep.USERNAME_ARG, db.getUsername())
        command.addArgumentValue(DbUrlConnectionArgumentsCommandStep.PASSWORD_ARG, db.getPassword())
        command.addArgumentValue(GenerateChangelogCommandStep.OVERWRITE_OUTPUT_FILE_ARG, true)
        command.addArgumentValue(GenerateChangelogCommandStep.CHANGELOG_FILE_ARG, file)
        command.addArgumentValue(PreCompareCommandStep.DIFF_TYPES_ARG, TYPES)
        command.addArgumentValue(GenerateChangelogCommandStep.TARGET_DATABASES_ARG, targetDatabases)
        command.addArgumentValue(GenerateChangelogCommandStep.TRANSLATE_OBJECTS_ARG, translateObjects)
        command.setOutput(new ByteArrayOutputStream())
        command.execute()
    }

    protected void dropEverything() {
        CommandUtil.runDropAll(db)
        sql(cleanUpStatements as String[])
    }

    def setup() {
        prepare()
        dropEverything()
        sql(setupStatements as String[])
        sql(logicStatements as String[])
    }

    def cleanup() {
        dropEverything()
    }

    static final String OTHER = "lbother"

    protected String getOtherUrl() {
        return db.getConnectionUrl().replaceFirst(/(\/|databaseName=)lbcat/, "\$1" + OTHER)
    }

    protected void otherSql(List<String> statements) {
        DriverManager.getConnection(otherUrl, db.getUsername(), db.getPassword()).withCloseable { connection ->
            connection.createStatement().withCloseable { statement -> statements.each { statement.execute(it) } }
        }
    }

    /** Writes what brings this database to the state of the other one. */
    protected String diff(String file) {
        def messages = new ByteArrayOutputStream()
        CommandScope command = new CommandScope(DiffChangelogCommandStep.COMMAND_NAME)
        command.addArgumentValue(ReferenceDbUrlConnectionCommandStep.REFERENCE_URL_ARG, otherUrl)
        command.addArgumentValue(ReferenceDbUrlConnectionCommandStep.REFERENCE_USERNAME_ARG, db.getUsername())
        command.addArgumentValue(ReferenceDbUrlConnectionCommandStep.REFERENCE_PASSWORD_ARG, db.getPassword())
        command.addArgumentValue(DbUrlConnectionArgumentsCommandStep.URL_ARG, db.getConnectionUrl())
        command.addArgumentValue(DbUrlConnectionArgumentsCommandStep.USERNAME_ARG, db.getUsername())
        command.addArgumentValue(DbUrlConnectionArgumentsCommandStep.PASSWORD_ARG, db.getPassword())
        command.addArgumentValue(DiffChangelogCommandStep.CHANGELOG_FILE_ARG, file)
        command.setOutput(messages)
        command.execute()
        return messages.toString()
    }

    /** What the tables for tenants are written with here. */
    protected Map<String, String> getTenantSql() {
        return [
                mssql     : [id: "INT IDENTITY(1,1)", uuid: "UNIQUEIDENTIFIER", yes: "1", bool: "BIT", text: "NVARCHAR(400)"],
                mysql     : [id: "INT AUTO_INCREMENT", uuid: "CHAR(36)", yes: "TRUE", bool: "BOOLEAN", text: "VARCHAR(400)"],
                postgresql: [id: "INT GENERATED BY DEFAULT AS IDENTITY", uuid: "UUID", yes: "TRUE", bool: "BOOLEAN", text: "VARCHAR(400)"]
        ][databaseName]
    }

    /** Refuses a grant before the tenant has a plan, and adds every unit to unit_tree. */
    abstract List<String> getTenantTriggers()

    static String uuid(int number) {
        return "00000000-0000-0000-0000-" + String.format("%012d", number)
    }

    protected void createTenants() {
        def t = tenantSql
        sql("CREATE TABLE tenant (tenant_id ${t.id} PRIMARY KEY, uuid ${t.uuid} NOT NULL UNIQUE, slug VARCHAR(20) NOT NULL UNIQUE)".toString(),
                "CREATE TABLE plan_type (code VARCHAR(10) PRIMARY KEY, uuid ${t.uuid} NOT NULL UNIQUE)".toString(),
                // refers to itself, and is referred to by a number
                """CREATE TABLE unit (unit_id ${t.id} PRIMARY KEY, uuid ${t.uuid} NOT NULL UNIQUE, tenant_id INT, name ${t.text} NOT NULL, parent_uuid ${t.uuid}, created_by ${t.uuid},
                    FOREIGN KEY (parent_uuid) REFERENCES unit (uuid))""".toString(),
                "CREATE TABLE unit_tree (id ${t.id} PRIMARY KEY, uuid ${t.uuid} NOT NULL, tenant_id INT NOT NULL, ancestor ${t.uuid} NOT NULL, descendant ${t.uuid} NOT NULL)".toString(),
                "CREATE TABLE subscription (id ${t.id} PRIMARY KEY, uuid ${t.uuid} NOT NULL UNIQUE, tenant_id INT NOT NULL UNIQUE, plan_code VARCHAR(10) NOT NULL REFERENCES plan_type (code))".toString(),
                // two of its keys have the same value for some tenants
                """CREATE TABLE access_role (id ${t.id} PRIMARY KEY, uuid ${t.uuid} NOT NULL UNIQUE, tenant_id INT NOT NULL, code VARCHAR(20) NOT NULL, unit_id INT, details ${t.text},
                    UNIQUE (tenant_id, code), FOREIGN KEY (unit_id) REFERENCES unit (unit_id))""".toString(),
                "CREATE TABLE access_grant (id ${t.id} PRIMARY KEY, uuid ${t.uuid} NOT NULL UNIQUE, role_uuid ${t.uuid} NOT NULL, plan_uuid ${t.uuid} NOT NULL, FOREIGN KEY (role_uuid) REFERENCES access_role (uuid))".toString(),
                "CREATE TABLE scope (scope_id INT PRIMARY KEY, uuid ${t.uuid} NOT NULL UNIQUE, tenant_id INT)".toString(),
                "INSERT INTO tenant (uuid, slug) VALUES ('${uuid(1)}', 'one'), ('${uuid(2)}', 'two'), ('${uuid(3)}', 'three')".toString(),
                "INSERT INTO plan_type VALUES ('basic', '${uuid(10)}')".toString())
        sql("INSERT INTO unit (uuid, tenant_id, name, parent_uuid, created_by) VALUES ('${uuid(23)}', 1, 'Root \u00e9', NULL, '${uuid(1)}')".toString(),
                "INSERT INTO unit (uuid, tenant_id, name, parent_uuid, created_by) VALUES ('${uuid(22)}', 1, 'Middle', '${uuid(23)}', '${uuid(99)}')".toString(),
                "INSERT INTO unit (uuid, tenant_id, name, parent_uuid, created_by) VALUES ('${uuid(21)}', 1, 'Leaf', '${uuid(22)}', NULL)".toString(),
                "INSERT INTO unit (uuid, tenant_id, name, parent_uuid, created_by) VALUES ('${uuid(24)}', 2, 'Other', NULL, NULL)".toString(),
                "INSERT INTO unit (uuid, tenant_id, name, parent_uuid, created_by) VALUES ('${uuid(25)}', NULL, 'Shared', NULL, NULL)".toString(),
                "INSERT INTO unit_tree (uuid, tenant_id, ancestor, descendant) SELECT CASE uuid WHEN '${uuid(21)}' THEN '${uuid(41)}' WHEN '${uuid(22)}' THEN '${uuid(42)}' ELSE '${uuid(43)}' END, tenant_id, uuid, uuid FROM unit WHERE tenant_id = 1"
                        .replace("SELECT CASE uuid", databaseName == "mysql" ? "SELECT CASE uuid" : "SELECT CAST(CASE uuid").replace(" END, tenant_id", databaseName == "mysql" ? " END, tenant_id" : " END AS ${t.uuid}), tenant_id").toString(),
                "INSERT INTO subscription (uuid, tenant_id, plan_code) VALUES ('${uuid(31)}', 1, 'basic')".toString(),
                "INSERT INTO access_role (uuid, tenant_id, code, unit_id, details) VALUES ('${uuid(51)}', 1, 'ADMIN', (SELECT unit_id FROM unit WHERE uuid = '${uuid(21)}'), '{\"path\": \"a${databaseName == 'mysql' ? '\\\\' : '\\'}b\", \"it''s\": \"${uuid(22)}\", \"\u00e9\": \"${uuid(25)}\"}')".toString(),
                "INSERT INTO access_role (uuid, tenant_id, code) VALUES ('${uuid(52)}', 1, 'USER'), ('${uuid(53)}', 2, 'ADMIN')".toString(),
                "INSERT INTO access_grant (uuid, role_uuid, plan_uuid) VALUES ('${uuid(61)}', '${uuid(51)}', '${uuid(10)}'), ('${uuid(62)}', '${uuid(53)}', '${uuid(10)}')".toString(),
                "INSERT INTO scope VALUES (1, '${uuid(71)}', 1)".toString())
        sql(tenantTriggers as String[])
    }

    protected void dropTenants() {
        ["access_grant", "access_role", "subscription", "unit_tree", "unit", "scope", "plan_type", "tenant"].each { sql("DROP TABLE IF EXISTS $it".toString()) }
    }

    protected void exportTenant(String file, String tenant = "1", String targets = null) {
        CommandScope command = new CommandScope(GenerateChangelogCommandStep.COMMAND_NAME)
        command.addArgumentValue(DbUrlConnectionArgumentsCommandStep.URL_ARG, db.getConnectionUrl())
        command.addArgumentValue(DbUrlConnectionArgumentsCommandStep.USERNAME_ARG, db.getUsername())
        command.addArgumentValue(DbUrlConnectionArgumentsCommandStep.PASSWORD_ARG, db.getPassword())
        command.addArgumentValue(GenerateChangelogCommandStep.OVERWRITE_OUTPUT_FILE_ARG, true)
        command.addArgumentValue(GenerateChangelogCommandStep.CHANGELOG_FILE_ARG, file)
        command.addArgumentValue(GenerateChangelogCommandStep.TARGET_DATABASES_ARG, targets)
        command.addArgumentValue(GenerateChangelogCommandStep.TENANT_ID_ARG, tenant)
        command.setOutput(new ByteArrayOutputStream())
        command.execute()
    }

    protected void setUpTenant(String file, String tenant) {
        if (tenant != null) {
            System.setProperty("tenant_id", tenant)
        }
        try {
            CommandUtil.runUpdate(db, file)
        } finally {
            System.clearProperty("tenant_id")
        }
    }

    @Unroll
    def "the rows of a tenant are a #format changelog that sets up another one"() {
        given:
        dropTenants()
        createTenants()
        def file = "target/tenant-${databaseName}.$format".toString()
        def rowsOf = { tenant -> ["unit", "unit_tree", "subscription", "access_role"].collectEntries { [it, query("SELECT COUNT(*) FROM $it WHERE tenant_id = $tenant") as int] } }

        when:
        exportTenant(file, "1", (ALL - databaseName).join(","))
        def text = new File(file).text
        exportTenant(file, "1", (ALL - databaseName).join(","))

        then: "it is the same each time, and has nothing of other tenants or of all of them"
        new File(file).text == text
        !text.contains(uuid(24)) && !text.contains(uuid(53)) && !text.contains(uuid(62)) && !text.contains(uuid(71))
        !text.contains("tableName=\"tenant\"") && !(text =~ /(?i)dbms="?(mssql|mysql|postgresql)"? id/)

        when:
        setUpTenant(file, "3")

        then: "it has the same rows"
        rowsOf(3) == [unit: 3, unit_tree: 3, subscription: 1, access_role: 2]
        rowsOf(3) == rowsOf(1)
        rowsOf(2) == [unit: 1, unit_tree: 0, subscription: 0, access_role: 1]
        query("SELECT name FROM unit WHERE tenant_id = 3 AND parent_uuid IS NULL") == "Root \u00e9"
        count("access_grant") == 3
        count("scope") == 1

        and: "they refer to each other, and to what all tenants share"
        query("""SELECT COUNT(*) FROM unit leaf JOIN unit middle ON middle.uuid = leaf.parent_uuid JOIN unit root ON root.uuid = middle.parent_uuid
            WHERE leaf.name = 'Leaf' AND leaf.tenant_id = 3 AND middle.tenant_id = 3 AND root.tenant_id = 3""") == 1
        query("SELECT COUNT(*) FROM access_role r JOIN unit u ON u.unit_id = r.unit_id WHERE r.tenant_id = 3 AND u.tenant_id = 3 AND u.name = 'Leaf' AND r.code = 'ADMIN'") == 1
        query("SELECT COUNT(*) FROM access_grant g JOIN access_role r ON r.uuid = g.role_uuid WHERE r.tenant_id = 3 AND g.plan_uuid = '${uuid(10)}'".toString()) == 1
        query("SELECT COUNT(*) FROM unit u JOIN tenant t ON t.uuid = u.created_by WHERE u.tenant_id = 3 AND t.tenant_id = 3") == 1
        query("SELECT COUNT(*) FROM unit WHERE tenant_id = 3 AND created_by = '${uuid(99)}'".toString()) == 1

        and: "so does text"
        def middle = query("SELECT uuid FROM unit WHERE tenant_id = 3 AND name = 'Middle'").toString().toLowerCase()
        middle ==~ /[0-9a-f]{8}-[0-9a-f]{4}-3[0-9a-f]{3}-8[0-9a-f]{3}-[0-9a-f]{12}/
        def expected = UUID.nameUUIDFromBytes("3:${uuid(22)}".getBytes("UTF-8")).toString()
        middle[0..12] == expected[0..12] && middle[14..17] == expected[14..17] && middle[20..-1] == expected[20..-1]
        query("SELECT details FROM access_role WHERE tenant_id = 3 AND code = 'ADMIN'") == "{\"path\": \"a\\b\", \"it's\": \"$middle\", \"\u00e9\": \"${uuid(25)}\"}"

        when: "running it again without its history"
        sql("DELETE FROM $history".toString())
        setUpTenant(file, "3")

        then:
        rowsOf(3) == rowsOf(1)
        query("SELECT COUNT(*) FROM $history WHERE EXECTYPE <> 'MARK_RAN'") == 0

        when: "another tenant already has a role with the same code, which isn't the one that the grant is for"
        setUpTenant(file, "2")

        then: "it stops instead of leaving out the grant"
        def e = thrown(Exception)
        e.message.contains("tenant-2-data-access_grant")
        rowsOf(2) == [unit: 4, unit_tree: 3, subscription: 1, access_role: 2]
        count("access_grant") == 3

        cleanup:
        dropTenants()

        where:
        format << ["xml", "yaml", "json"]
    }

    def "a tenant changelog refuses to run for the wrong tenant"() {
        given:
        dropTenants()
        createTenants()
        def file = "target/tenant-refused-${databaseName}.xml".toString()
        exportTenant(file)

        when:
        setUpTenant(file, tenant)

        then:
        def e = thrown(Exception)
        def messages = []
        for (Throwable cause = e; cause != null; cause = cause.cause) { messages << cause.message }
        messages.join().contains(message)
        count("access_role") == 3

        cleanup:
        dropTenants()

        where:
        tenant | message
        "1"    | "can't be the one that this changelog was made from"
        "99"   | "It has to be in tenant"
        null   | "Pass the tenant to set up"
    }

    @Unroll
    def "a #format changelog with differences makes the databases the same"() {
        given:
        def file = "target/diff-${databaseName}.${format == 'sql' ? databaseName + '.' : ''}$format".toString()
        def second = file.replace("diff-", "diff-second-")
        [file, second].each { new File(it).delete() }
        admin("DROP DATABASE IF EXISTS $OTHER", "CREATE DATABASE $OTHER")
        otherSql(setupStatements + logicStatements + changeStatements)
        sql(extraStatements as String[])

        when: "comparing twice into the same file"
        diff(file)
        def first = new File(file).text
        diff(file)

        then: "nothing is added the second time"
        new File(file).text == first

        when:
        CommandUtil.runUpdate(db, file)
        diff(second)

        then: "no differences are left"
        !new File(second).exists() || new File(second).text == ""

        when: "using the changed objects"
        sql("DELETE FROM audit", "INSERT INTO country (code, name) VALUES ('RW', 'Rwanda')",
                "INSERT INTO city (country_code, name) VALUES ('RW', 'Kigali')")

        then:
        query("SELECT COUNT(*) FROM audit WHERE message = 'new Rwanda'") == 1
        query("SELECT COUNT(*) FROM audit WHERE message = 'Kigali!'") == 1
        query("SELECT COUNT(*) FROM v_label WHERE label = 'Town: Kigali'") == 1
        query("SELECT COUNT(*) FROM v_new") > 0

        when: "running it against a database that is up to date"
        sql("DELETE FROM $history")
        CommandUtil.runUpdate(db, file)

        then: "nothing is needed"
        query("SELECT COUNT(*) FROM $history WHERE EXECTYPE <> 'MARK_RAN'") == 0

        when: "a difference comes back"
        sql("DROP VIEW v_new")
        diff(file)
        CommandUtil.runUpdate(db, file)

        then: "it gets a new changeset in the same file"
        query("SELECT COUNT(*) FROM $history WHERE EXECTYPE <> 'MARK_RAN'") == 1
        query("SELECT COUNT(*) FROM $history WHERE ID = 'view-v_new-2'") == 1
        query("SELECT COUNT(*) FROM v_new") > 0

        cleanup:
        admin("DROP DATABASE IF EXISTS $OTHER")

        where:
        format << ["xml", "yaml", "json", "sql"]
    }

    @Unroll
    def "a generated #format changelog recreates the database and can be run again"() {
        given:
        def file = "target/generated-${databaseName}.${format == 'sql' ? databaseName + '.' : ''}$format".toString()

        sql(KINDS[databaseName] as String[])
        def contents = contents

        when: "generating twice"
        generate(file)
        def first = new File(file).text
        generate(file)

        then: "nothing changes"
        new File(file).text == first

        when: "recreating the database"
        dropEverything()
        CommandUtil.runUpdate(db, file)

        then: "every value is the same"
        getContents() == contents
        count("country") == 3
        count("city") == 2
        count("log") == 3
        count("v_city") == 2
        count("audit") == 0
        count("contact") == 1
        count("v_label") == 2
        query("SELECT note FROM country WHERE code = 'UG'") == "It's \"Kampala\";\nline two"

        query("SELECT ${quoted('order')} FROM ${quoted('OrderLine')} WHERE ${quoted('lineNo')} = 7") == "seven"

        when: "running it against a database that already has everything"
        sql("DELETE FROM $history")
        CommandUtil.runUpdate(db, file)

        then: "nothing fails and nothing is added"
        count("country") == 3
        count("city") == 2
        count("log") == 3
        query("SELECT COUNT(*) FROM $history WHERE EXECTYPE <> 'MARK_RAN'") == 0

        when: "rows are missing"
        sql("DELETE FROM country WHERE code = 'CI'", "DELETE FROM log WHERE message = 'b'",
                "DELETE FROM $history")
        CommandUtil.runUpdate(db, file)

        then: "only those come back"
        count("country") == 3
        count("log") == 3
        query("SELECT COUNT(*) FROM $history WHERE EXECTYPE <> 'MARK_RAN'") == 2

        when: "relying on default values"
        sql("INSERT INTO contact (id, number) VALUES (2, '4@6')")

        then:
        query("SELECT tag FROM contact WHERE id = 2") == "new"

        when: "adding a row after the generated ones"
        sql("INSERT INTO city (country_code, name) VALUES ('UG', 'Gulu')")

        then: "it gets an id of its own, and the trigger fires"
        count("city") == 3
        query("SELECT message FROM audit") == "Gulu"

        when: "calling the procedure"
        sql(callAddCity("Mombasa"))

        then:
        count("city") == 4
        count("audit") == 2

        when: "breaking the check constraint"
        sql("INSERT INTO city (country_code, name) VALUES ('UG', '')")

        then:
        thrown(SQLException)

        where:
        format << ["xml", "yaml", "json", "sql"]
    }

    static final List<String> ALL = ["mssql", "mysql", "postgresql"]

    /** Columns of all sorts, with values that are easy to lose. Rows have an id, and flag, amount, moment and label mean the same everywhere. */
    static final Map<String, List<String>> KINDS = [
            mssql     : ["""CREATE TABLE kinds (id INT NOT NULL PRIMARY KEY NONCLUSTERED, flag BIT NOT NULL DEFAULT 1, tiny TINYINT, amount MONEY, exact DECIMAL(12, 3),
                            moment DATETIME2(3) DEFAULT SYSDATETIME(), created DATETIME DEFAULT GETDATE(), zoned DATETIMEOFFSET(3), day DATE DEFAULT GETDATE(), hour TIME(2),
                            guid UNIQUEIDENTIFIER DEFAULT NEWID(), doc XML, label NVARCHAR(MAX) DEFAULT 'none', plain VARCHAR(MAX), version ROWVERSION, place HIERARCHYID, bytes VARBINARY(MAX), doubled AS id * 2)""",
                         """INSERT INTO kinds (id, created, guid, flag, tiny, amount, exact, moment, zoned, day, hour, label) VALUES
                            (1, '2024-01-02T03:04:05', '6f9619ff-8b86-d011-b42d-00c04fc964ff', 1, 255, 12.3456, 123456789.123, '2024-02-29T10:11:12.345', '2024-02-29T10:11:12.345+03:00', '2024-02-29', '23:59:58.12', N'\\ caf\u00e9')"""],
            mysql     : ["""CREATE TABLE kinds (id INT NOT NULL PRIMARY KEY, flag BOOLEAN NOT NULL DEFAULT TRUE, tiny TINYINT UNSIGNED, big BIGINT UNSIGNED, amount DECIMAL(19, 4),
                            moment DATETIME(3) DEFAULT CURRENT_TIMESTAMP(3), created TIMESTAMP DEFAULT CURRENT_TIMESTAMP, day DATE, hour TIME(2), guid CHAR(36) DEFAULT (UUID()),
                            doc JSON, label LONGTEXT, plain TEXT, size ENUM('S', 'it''s') NOT NULL DEFAULT 'S', options SET('a', 'b'), made YEAR, bytes BLOB, doubled INT GENERATED ALWAYS AS (id * 2) STORED)""",
                         """INSERT INTO kinds (id, created, guid, flag, tiny, big, amount, moment, day, hour, doc, label, size, options, made) VALUES
                            (1, '2024-01-02 03:04:05', '6f9619ff-8b86-d011-b42d-00c04fc964ff', 1, 255, 18446744073709551615, 12.3456, '2024-02-29 10:11:12.345', '2024-02-29', '23:59:58.12', '{"a": 1}', '\\\\ caf\u00e9', 'it''s', 'a,b', 2024)"""],
            postgresql: ["""CREATE TYPE size AS ENUM ('S', 'it''s')""",
                         """CREATE DOMAIN percentage AS INT DEFAULT 5 CHECK (VALUE >= 0 AND VALUE <= 100)""",
                         """CREATE TABLE kinds (id INT NOT NULL PRIMARY KEY, flag BOOLEAN NOT NULL DEFAULT TRUE, amount MONEY, exact NUMERIC, moment TIMESTAMP(3) DEFAULT now(),
                            created TIMESTAMPTZ DEFAULT now(), day DATE DEFAULT CURRENT_DATE, hour TIME(2), guid UUID DEFAULT gen_random_uuid(), doc JSONB, label TEXT DEFAULT 'none',
                            code TEXT UNIQUE, size size NOT NULL DEFAULT 'S', share percentage, tags TEXT[], address INET, bytes BYTEA, doubled INT GENERATED ALWAYS AS (id * 2) STORED)""",
                         """INSERT INTO kinds (id, created, guid, flag, exact, moment, day, hour, doc, label, code, size, share, tags, address) VALUES
                            (1, '2024-01-02 03:04:05', '6f9619ff-8b86-d011-b42d-00c04fc964ff', TRUE, 1234567.891, '2024-02-29 10:11:12.345', '2024-02-29', '23:59:58.12', '{"a": 1}', '\\ caf\u00e9', 'k', 'it''s', 7, '{a,b}', '10.0.0.1')"""]]

    /** Where the changelogs that support every database are kept, by the database that they were generated from. */
    static final String EXPECTED = "changelogs/generated/target-databases-"

    /** SQL Server makes up names for constraints that have none. */
    static String withoutRandomNames(String changelog) {
        return changelog.replaceAll(/\b((?:PK|UQ|FK|DF|CK)__\w+?__)(?:[0-9A-F]{8}){1,2}\b/, '$1').replace("\r\n", "\n")
    }

    def "a changelog for every database is as expected"() {
        given: "after a change, copy the file from the target directory to update what is expected"
        def file = "target/target-databases-${databaseName}.xml".toString()
        sql(KINDS[databaseName] as String[])

        when:
        generate(file, (ALL - databaseName).join(","))

        then:
        withoutRandomNames(new File(file).text) == withoutRandomNames(getClass().getClassLoader().getResource(EXPECTED + databaseName + ".xml").text)
    }

    @Unroll
    def "a changelog generated from #source runs here"() {
        given:
        def changelog = getClass().getClassLoader().getResource(EXPECTED + source + ".xml").text
        def file = "target/from-${source}-on-${databaseName}.xml".toString()
        def placeholders = new XmlSlurper().parseText(changelog).changeSet
                .findAll { it.stop.size() > 0 && it.@dbms.text() == databaseName }.collect { it.@id.text() }
        dropEverything()

        when:
        new File(file).text = changelog
        def failure = null
        try {
            CommandUtil.runUpdate(db, file)
        } catch (CommandExecutionException e) {
            failure = e.message
        }

        then: "everything runs up to the first thing that has to be written by hand"
        placeholders.isEmpty() == (source == databaseName)
        source == databaseName ? failure == null : failure.contains("can't be converted for $databaseName")

        when: "those have been filled in"
        new File(file).text = changelog.replaceAll(/(?s)<stop>.*?<\/stop>/, "<empty/>")
        CommandUtil.runUpdate(db, file)

        then:
        count("country") == 3
        count("city") == 2
        count("log") == 3
        count("v_city") == 2
        count("kinds") == 1
        query("SELECT CASE WHEN created = '2024-01-02 03:04:05' THEN 1 ELSE 0 END FROM kinds") == 1
        query("SELECT guid FROM kinds").toString().equalsIgnoreCase("6f9619ff-8b86-d011-b42d-00c04fc964ff")
        query("SELECT doubled FROM kinds") == 2
        query("SELECT label FROM kinds").toString().contains("\\ caf\u00e9")
        query("SELECT CASE WHEN moment = '2024-02-29 10:11:12.345' THEN 1 ELSE 0 END FROM kinds") == 1

        count("setting") == 3
        query("SELECT COUNT(*) FROM setting WHERE content IS NOT NULL AND happened IS NOT NULL") == 1
        // SQL Server keeps a disabled foreign key, others don't have it
        query("SELECT COUNT(*) FROM information_schema.table_constraints WHERE constraint_name = 'fk_setting_off'") == (source == "mssql" && databaseName == "mssql" ? 1 : 0)

        when: "using a value that is only unique among the active ones"
        def refused = 0
        def on = databaseName == "postgresql" ? "TRUE" : "1"
        sql("UPDATE setting SET code = 'b' WHERE active <> $on")
        try {
            sql("UPDATE setting SET active = $on WHERE code = 'b'")
        } catch (SQLException ignored) {
            refused++
        }

        then: "MySQL can't have had such an index"
        refused == (source == "mysql" ? 0 : 1)

        when: "adding rows"
        sql("INSERT INTO city (country_code, name) VALUES ('UG', 'Jinja')", "INSERT INTO kinds (id) VALUES (2)")

        then: "the identity continues after the imported rows, and default values are filled in"
        query("SELECT MAX(id) FROM city") == 3
        query("SELECT CASE WHEN flag IS NOT NULL AND moment IS NOT NULL AND created IS NOT NULL AND guid IS NOT NULL THEN 1 ELSE 0 END FROM kinds WHERE id = 2") == 1

        when: "breaking a rule"
        sql("INSERT INTO city (country_code, name) VALUES ('XX', 'Nowhere')")

        then:
        thrown(SQLException)

        when: "running it again without a history"
        sql("DELETE FROM $history")
        CommandUtil.runUpdate(db, file)

        then: "only the placeholders are run, because their objects still don't exist"
        query("SELECT COUNT(*) FROM $history WHERE EXECTYPE <> 'MARK_RAN' AND ID NOT IN (${(placeholders + 'none').collect { "'$it'" }.join(",")})") == 0

        where:
        source << ALL
    }

    def "generating again keeps what was filled in for every database"() {
        given:
        def file = "target/regenerated-${databaseName}.xml".toString()
        new File("target").listFiles().findAll { it.name.startsWith("regenerated-${databaseName}.xml") }.each { it.delete() }
        def backup = new File(file + ".bak")
        def targets = (ALL - databaseName).join(",")
        def filledIn = { new File(file).text.count("<sql>SELECT 1</sql>") }

        when: "filling in the placeholders"
        generate(file, targets)
        def generated = new File(file).text
        def filled = generated.replaceAll(/(?s)<stop>.*?<\/stop>/, "<sql>SELECT 1</sql>")
        new File(file).text = filled
        def total = filledIn()
        generate(file, targets)

        then: "they are still there"
        total > 0
        new XmlSlurper().parseText(new File(file).text).changeSet*.@id*.text() == new XmlSlurper().parseText(generated).changeSet*.@id*.text()
        !new File(file).text.contains("<stop>")
        new File(file).text.count(">SELECT 1</sql>") == total
        !backup.exists()

        when: "the source of some has changed"
        def ids = new XmlSlurper().parseText(generated).changeSet*.@id*.text()
        sql(changeStatements as String[])
        generate(file, targets)
        def after = new XmlSlurper().parseText(new File(file).text)

        then: "only those are placeholders again, and nothing that was written is lost"
        after.changeSet.find { it.@id.text() ==~ /function-city_label.*-(mysql|mssql|postgresql)/ && it.@dbms.text() != databaseName }.stop.size() == 1
        after.changeSet.count { it.@id.text() in ids && it.sql.text() == "SELECT 1" } > 0
        backup.text.count(">SELECT 1</sql>") == total

        and: "the ids of everything else stay the same"
        after.changeSet*.@id*.text().containsAll(ids.findAll { it.startsWith("table-country") || it.startsWith("data-") })
    }

    def "objects are translated once, until their source changes"() {
        given:
        def file = "target/translated-${databaseName}.xml".toString()
        new File("target").listFiles().findAll { it.name.startsWith("translated-${databaseName}.xml") }.each { it.delete() }
        def backup = new File(file + ".bak")
        def targets = (ALL - databaseName).join(",")
        def translate = { translator -> translator.during { generate(file, targets, "all") } }
        def placeholders = { new XmlSlurper().parseText(new File(file).text).changeSet.findAll { it.stop.size() > 0 }*.@id*.text() }

        when: "one object has no translation"
        def first = new DraftingTranslator(refused: ["v_label"])
        translate(first)
        def written = new File(file).text
        def ids = new XmlSlurper().parseText(written).changeSet*.@id*.text()

        then: "that one stays a placeholder, and what uses it comes after it"
        first.requests*.name().containsAll(["city_label", "v_label", "a_label", "add_city"])
        first.requests*.targetDatabase().toSet() == (ALL - databaseName).toSet()
        (ALL - databaseName).every { "view-v_label-$it".toString() in placeholders() && !("view-a_label-$it".toString() in placeholders()) }
        (ALL - databaseName).every { ids.indexOf("view-v_label-$it".toString()) < ids.indexOf("view-a_label-$it".toString()) }
        ids.findAll { it in placeholders() }.min { ids.indexOf(it) } == ids[ids.findIndexOf { it in placeholders() }]
        written.count("labels=\"needs-review\"") > 4

        and: "no row, address or password is sent"
        def sent = first.requests.toString()
        !sent.contains("Nairobi") && !sent.contains("Uganda") && !sent.contains(db.connectionUrl) && !sent.contains(db.password)

        when: "generating again"
        def second = new DraftingTranslator(refused: ["v_label"])
        translate(second)

        then: "only what is still missing is asked for, and nothing changes"
        second.requests*.name().toSet() - "address" == ["v_label"].toSet()
        new File(file).text == written
        !backup.exists()

        when: "somebody reviewed one, and the source of others changed"
        def reviewed = written.replace("labels=\"needs-review\"", "")
        new File(file).text = reviewed
        sql(changeStatements as String[])
        def third = new DraftingTranslator()
        translate(third)
        def after = new XmlSlurper().parseText(new File(file).text)

        then: "only those are translated again, and the old version is kept"
        third.requests*.name().contains("city_label")
        backup.text == reviewed
        after.changeSet.find { it.@id.text().startsWith("function-city_label-") && it.@dbms.text() != databaseName }.@labels.text() == "needs-review"
        !third.requests*.name().contains("default_tag")
        after.changeSet.findAll { it.@id.text().startsWith("function-default_tag-") }.every { it.@labels.text() == "" }
    }

    @Unroll
    def "what is missing from a changelog generated from #source can be created by hand"() {
        given:
        def file = "target/by-hand-${source}-on-${databaseName}.xml".toString()
        def changelog = getClass().getClassLoader().getResource(EXPECTED + source + ".xml").text
        def missing = new XmlSlurper().parseText(changelog).changeSet.findAll { it.stop.size() > 0 && it.@dbms.text() == databaseName }.collect { it.@id.text() }
        def names = ["city_label", "v_label", "a_label", "ck_city_name"].findAll { name -> missing.any { it.contains(name) } }
        new File(file).text = changelog.replaceAll(/(?s)<changeSet .*?<\/changeSet>/) { String changeSet ->
            def id = (changeSet =~ /id="([^"]*)"/)[0][1]
            // the second function with this name has another one here
            return names.any { id.contains(it) } && !id.contains("integer-text") ? changeSet : changeSet.replaceAll(/(?s)<stop>.*?<\/stop>/, "<empty/>")
        }
        dropEverything()

        when:
        CommandUtil.runUpdate(db, file)

        then:
        def e = thrown(CommandExecutionException)
        names.any { e.message.contains(it) }

        when:
        sql(logicStatements.findAll { statement -> names.any { statement.contains(it) } } as String[])
        CommandUtil.runUpdate(db, file)

        then:
        noExceptionThrown()

        where:
        source << ALL.findAll { it != databaseName }
    }
}
