package liquibase.command.core

import liquibase.Scope
import liquibase.diff.output.changelog.portable.DatabaseObjectTranslator
import liquibase.servicelocator.StandardServiceLocator

/**
 * Stands in for a model: knows what the objects of {@link AbstractGeneratedChangelogTest} look like on each database.
 */
class DraftingTranslator implements DatabaseObjectTranslator {

    static final String MODEL = "a test"

    private static final Map<String, Map<String, List<String>>> DRAFTS = [
            mssql     : [
                    default_tag            : ["CREATE FUNCTION default_tag() RETURNS NVARCHAR(20) AS BEGIN RETURN 'new'; END"],
                    city_label             : ["CREATE FUNCTION city_label(@name NVARCHAR(100)) RETURNS NVARCHAR(200) AS BEGIN RETURN 'City: ' + @name; END"],
                    city_label_integer_text: ["CREATE FUNCTION city_label_integer_text(@id INT, @extra NVARCHAR(MAX)) RETURNS NVARCHAR(MAX) AS BEGIN RETURN (SELECT dbo.city_label(name) + @extra FROM city WHERE id = @id); END"],
                    v_label                : ["CREATE VIEW v_label AS SELECT dbo.city_label(name) AS label FROM city"],
                    ck_city_name           : ["ALTER TABLE city ADD CONSTRAINT ck_city_name CHECK (LEN(name) > 0)"],
                    add_city               : ["CREATE PROCEDURE add_city @name NVARCHAR(100) AS BEGIN SET NOCOUNT ON; INSERT INTO city (country_code, name) VALUES ('KE', @name); END"],
                    trg_city               : ["CREATE TRIGGER trg_city ON city AFTER INSERT AS BEGIN SET NOCOUNT ON; INSERT INTO audit (message) SELECT name FROM inserted; END"],
                    z_first                : ["CREATE TRIGGER z_first ON city AFTER INSERT AS BEGIN SET NOCOUNT ON; INSERT INTO audit (message) SELECT name FROM inserted; END"],
                    a_second               : ["CREATE TRIGGER a_second ON city AFTER INSERT AS SET NOCOUNT ON"],
                    country_trg_off        : ["CREATE TRIGGER country_trg_off ON country AFTER UPDATE AS THROW 50000, 'must not fire', 1"],
            ],
            mysql     : [
                    default_tag            : ["CREATE FUNCTION default_tag() RETURNS VARCHAR(20) DETERMINISTIC RETURN 'new'"],
                    city_label             : ["CREATE FUNCTION city_label(name VARCHAR(100)) RETURNS VARCHAR(200) DETERMINISTIC BEGIN RETURN CONCAT('City: ', name); END"],
                    city_label_integer_text: ["CREATE FUNCTION city_label_integer_text(the_id INT, extra TEXT) RETURNS TEXT READS SQL DATA RETURN (SELECT CONCAT(city_label(name), extra) FROM city WHERE id = the_id)"],
                    v_label                : ["CREATE VIEW v_label AS SELECT city_label(name) AS label FROM city"],
                    ck_city_name           : ["ALTER TABLE city ADD CONSTRAINT ck_city_name CHECK (CHAR_LENGTH(name) > 0)"],
                    add_city               : ["CREATE PROCEDURE add_city(IN new_name VARCHAR(100)) BEGIN INSERT INTO city (country_code, name) VALUES ('KE', new_name); END"],
                    trg_city               : ["CREATE TRIGGER trg_city AFTER INSERT ON city FOR EACH ROW BEGIN INSERT INTO audit (message) VALUES (NEW.name); END"],
                    country_trg_off        : ["CREATE TRIGGER country_trg_off BEFORE UPDATE ON country FOR EACH ROW SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'must not fire'"],
            ],
            postgresql: [
                    id_list     : ["CREATE TYPE id_list AS (id INTEGER, label VARCHAR(10))"],
                    default_tag : ["CREATE FUNCTION default_tag() RETURNS VARCHAR LANGUAGE sql AS \$\$ SELECT 'new' \$\$"],
                    city_label  : ["CREATE FUNCTION city_label(name VARCHAR) RETURNS VARCHAR LANGUAGE sql AS \$\$ SELECT 'City: ' || \$1; \$\$"],
                    v_label     : ["CREATE VIEW v_label AS SELECT city_label(name) AS label FROM city;"],
                    ck_city_name: ["ALTER TABLE city ADD CONSTRAINT ck_city_name CHECK (length(name) > 0)"],
                    add_city    : ["CREATE PROCEDURE add_city(new_name VARCHAR) LANGUAGE plpgsql AS \$\$ BEGIN INSERT INTO city (country_code, name) VALUES ('KE', new_name); END \$\$"],
                    trg_city    : trigger("trg_city", "INSERT INTO audit VALUES (NEW.name);"),
                    z_first     : trigger("z_first", "INSERT INTO audit VALUES (NEW.name);"),
                    a_second    : trigger("a_second", ""),
            ]]

    final List<Request> requests = []
    /** Names to refuse. */
    Set<String> refused = []

    private static List<String> trigger(String name, String body) {
        return ["CREATE FUNCTION ${name}_run() RETURNS TRIGGER LANGUAGE plpgsql AS \$\$ BEGIN $body RETURN NEW; END \$\$".toString(),
                "CREATE TRIGGER $name AFTER INSERT ON city FOR EACH ROW EXECUTE FUNCTION ${name}_run()".toString()]
    }

    @Override
    String getName() {
        return MODEL
    }

    @Override
    Translation translate(Request request, String model) {
        requests << request
        def draft = request.name() == "a_label" ? ["CREATE VIEW a_label AS SELECT label FROM v_label"] : DRAFTS[request.targetDatabase()][request.name()]
        return new Translation(draft == null || request.name() in refused ? [] : draft, [], MODEL)
    }

    /** Has the commands that the closure runs use this translator. */
    void during(Closure action) {
        def translator = this
        def locator = new StandardServiceLocator() {
            @Override
            <T> List<T> findInstances(Class<T> type) {
                return type == DatabaseObjectTranslator ? [translator] : super.findInstances(type)
            }
        }
        Scope.child([(Scope.Attr.serviceLocator.name()): locator], { action.call() } as Scope.ScopedRunner)
    }
}
