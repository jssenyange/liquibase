package liquibase.diff.output.changelog.core

import liquibase.exception.UnexpectedLiquibaseException
import org.yaml.snakeyaml.Yaml
import spock.lang.Specification
import spock.lang.Unroll

class ChangelogAppenderTest extends Specification {

    static final String YAML = "databaseChangeLog:\n- changeSet:\n    id: b\n    changes:\n    - sql:\n        sql: |-\n          one\n\n            two\n"
    static final String JSON = '{ "databaseChangeLog": [\n  {"changeSet": {"id": "b", "sql": "x]}"}}\n]}'

    static List entries(String changelog) {
        return new Yaml().load(changelog)["databaseChangeLog"]
    }

    @Unroll
    def "yaml is added to a file laid out as #existing"() {
        when:
        def result = ChangelogAppender.appendYaml(existing, YAML)

        then:
        result.startsWith(existing.stripTrailing())
        entries(result)*.changeSet*.id == ["a", "b"]
        entries(result)[1].changeSet.changes[0].sql.sql == "one\n\n  two"

        where:
        existing << ["databaseChangeLog:\n- changeSet:\n    id: a\n",
                     "# mine\ndatabaseChangeLog:   # list\n\n  # first\n  - changeSet:\n      id: a",
                     "databaseChangeLog:\r\n    -   changeSet:\r\n            id: a\r\n\r\n",
                     "databaseChangeLog:\n  -\n    changeSet:\n      id: a\n"]
    }

    @Unroll
    def "json is added to a file laid out as #existing"() {
        when:
        def result = ChangelogAppender.appendJson(existing, JSON)

        then:
        entries(result)*.changeSet*.id == ids

        where:
        existing                                                         | ids
        '{"databaseChangeLog":[{"changeSet":{"id":"a","x":["]}"]}}]}'     | ["a", "b"]
        '{\n  "databaseChangeLog": [\n    {"changeSet": {"id": "a"}}\n  ]\n}\n' | ["a", "b"]
        '{"databaseChangeLog": [ ] }'                                    | ["b"]
    }

    def "nothing is written when the result would lose something"() {
        when:
        ChangelogAppender.appendYaml(existing, YAML)

        then:
        thrown(UnexpectedLiquibaseException)

        where:
        existing << ["databaseChangeLog: [{changeSet: {id: a}}]", "databaseChangeLog:\n- changeSet:\n    id: a\nother: 1\n"]
    }

    def "a file without changes stays the same"() {
        expect:
        ChangelogAppender.appendYaml(YAML, "databaseChangeLog: []\n") == YAML
        ChangelogAppender.appendJson(JSON, '{ "databaseChangeLog": [\n]}') == JSON
    }
}
