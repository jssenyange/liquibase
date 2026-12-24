package liquibase.structure.core;

/**
 * A stored function. {@link #getBody()} is the whole CREATE statement.
 * <p>
 * Where functions can be overloaded {@link #getName()} includes the argument types, and {@link #getFunctionName()} is
 * the name alone.
 */
public class Function extends StoredDatabaseLogic<Function> {

    @Override
    public boolean snapshotByDefault() {
        return false;
    }

    public String getFunctionName() {
        String name = getAttribute("functionName", String.class);
        return name == null ? getName() : name;
    }

    public Function setFunctionName(String functionName) {
        setAttribute("functionName", functionName);
        return this;
    }

    /**
     * @return the comma separated argument types, or null where functions can't be overloaded
     */
    public String getArguments() {
        return getAttribute("arg", String.class);
    }

    public Function setArguments(String arguments) {
        setAttribute("arg", arguments);
        return this;
    }
}
