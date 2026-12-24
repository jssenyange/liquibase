package liquibase.structure.core;

import liquibase.util.StringUtil;

/**
 * A trigger on a table or view. {@link #getBody()} is the whole CREATE statement.
 */
public class Trigger extends StoredDatabaseLogic<Trigger> {

    @Override
    public boolean snapshotByDefault() {
        return false;
    }

    public String getTableName() {
        return getAttribute("tableName", String.class);
    }

    public Trigger setTableName(String tableName) {
        setAttribute("tableName", tableName);
        return this;
    }

    /**
     * @return whether the trigger exists but doesn't fire
     */
    public boolean isDisabled() {
        return getAttribute("disabled", false);
    }

    public Trigger setDisabled(boolean disabled) {
        setAttribute("disabled", disabled ? Boolean.TRUE : null);
        return this;
    }

    /**
     * Names are only unique per table in some databases.
     */
    @Override
    public boolean equals(Object obj) {
        return super.equals(obj) && StringUtil.trimToEmpty(getTableName()).equalsIgnoreCase(StringUtil.trimToEmpty(((Trigger) obj).getTableName()));
    }

    @Override
    public int hashCode() {
        return super.hashCode();
    }

    @Override
    public String toString() {
        return getName() + " on " + getTableName();
    }
}
