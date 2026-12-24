package liquibase.structure.core;

import java.util.List;

/**
 * A custom data type. {@link #getBody()} is what follows its name in the CREATE statement.
 */
public class UserDefinedType extends StoredDatabaseLogic<UserDefinedType> {

    public enum Kind {
        /** A PostgreSQL enum. */
        ENUM,
        /** A PostgreSQL domain. */
        DOMAIN,
        /** A PostgreSQL composite type. */
        COMPOSITE,
        /** A SQL Server name for a built-in type. */
        ALIAS,
        /** A SQL Server table type. */
        TABLE
    }

    @Override
    public boolean snapshotByDefault() {
        return false;
    }

    public Kind getKind() {
        String kind = getAttribute("kind", String.class);
        return kind == null ? null : Kind.valueOf(kind);
    }

    public UserDefinedType setKind(Kind kind) {
        setAttribute("kind", kind.name());
        return this;
    }

    /**
     * @return for an alias or domain, the type it is based on
     */
    public String getBaseType() {
        return getAttribute("baseType", String.class);
    }

    public UserDefinedType setBaseType(String baseType) {
        setAttribute("baseType", baseType);
        return this;
    }

    /**
     * @return for an enum, its values in order
     */
    @SuppressWarnings("unchecked")
    public List<String> getValues() {
        return getAttribute("values", List.class);
    }

    public UserDefinedType setValues(List<String> values) {
        setAttribute("values", values);
        return this;
    }
}
