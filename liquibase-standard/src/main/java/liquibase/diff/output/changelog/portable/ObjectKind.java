package liquibase.diff.output.changelog.portable;

/**
 * The kinds of database object a generated change can act on, with the prefix used in changeset ids.
 */
public enum ObjectKind {
    TABLE("table"),
    VIEW("view"),
    COLUMN("column"),
    /** Only the default value of a column. */
    COLUMN_DEFAULT("default"),
    INDEX("index"),
    PRIMARY_KEY("primarykey"),
    FOREIGN_KEY("foreignkey"),
    UNIQUE_CONSTRAINT("unique"),
    CHECK_CONSTRAINT("check"),
    SEQUENCE("sequence"),
    TRIGGER("trigger"),
    TYPE("type"),
    /** One value of a PostgreSQL enum, with the type in place of the table. */
    TYPE_VALUE("value"),
    PROCEDURE("procedure"),
    FUNCTION("function"),
    ROW("data");

    private final String idPrefix;

    ObjectKind(String idPrefix) {
        this.idPrefix = idPrefix;
    }

    public String getIdPrefix() {
        return idPrefix;
    }
}
