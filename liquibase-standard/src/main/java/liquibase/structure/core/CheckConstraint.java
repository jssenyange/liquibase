package liquibase.structure.core;

import liquibase.structure.AbstractDatabaseObject;
import liquibase.structure.DatabaseObject;
import liquibase.util.StringUtil;

/**
 * A check constraint on a table. {@link #getBody()} is what follows its name in the ALTER TABLE statement.
 */
public class CheckConstraint extends AbstractDatabaseObject {

    @Override
    public boolean snapshotByDefault() {
        return false;
    }

    @Override
    public DatabaseObject[] getContainingObjects() {
        return new DatabaseObject[]{getSchema()};
    }

    @Override
    public String getName() {
        return getAttribute("name", String.class);
    }

    @Override
    public CheckConstraint setName(String name) {
        setAttribute("name", name);
        return this;
    }

    @Override
    public Schema getSchema() {
        return getAttribute("schema", Schema.class);
    }

    public CheckConstraint setSchema(Schema schema) {
        setAttribute("schema", schema);
        return this;
    }

    public String getTableName() {
        return getAttribute("tableName", String.class);
    }

    public CheckConstraint setTableName(String tableName) {
        setAttribute("tableName", tableName);
        return this;
    }

    public String getBody() {
        return getAttribute("body", String.class);
    }

    public CheckConstraint setBody(String body) {
        setAttribute("body", body);
        return this;
    }

    /**
     * @return whether the constraint exists but isn't enforced, for SQL Server where that isn't part of its definition
     */
    public boolean isDisabled() {
        return getAttribute("disabled", false);
    }

    public CheckConstraint setDisabled(boolean disabled) {
        setAttribute("disabled", disabled ? Boolean.TRUE : null);
        return this;
    }

    /**
     * @return whether SQL Server knows that all existing rows meet the constraint
     */
    public boolean isTrusted() {
        return getAttribute("trusted", true);
    }

    public CheckConstraint setTrusted(boolean trusted) {
        setAttribute("trusted", trusted ? null : Boolean.FALSE);
        return this;
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) {
            return true;
        }
        if (o == null || getClass() != o.getClass()) {
            return false;
        }
        CheckConstraint that = (CheckConstraint) o;
        if (getSchema() != null && that.getSchema() != null && !getSchema().equals(that.getSchema())) {
            return false;
        }
        return StringUtil.trimToEmpty(getName()).equalsIgnoreCase(StringUtil.trimToEmpty(that.getName()))
                && StringUtil.trimToEmpty(getTableName()).equalsIgnoreCase(StringUtil.trimToEmpty(that.getTableName()));
    }

    @Override
    public int hashCode() {
        return StringUtil.trimToEmpty(getName()).toLowerCase().hashCode();
    }

    @Override
    public String toString() {
        return getName() + " on " + getTableName();
    }
}
