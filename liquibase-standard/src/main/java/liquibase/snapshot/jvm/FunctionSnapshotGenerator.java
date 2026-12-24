package liquibase.snapshot.jvm;

import liquibase.database.Database;
import liquibase.database.core.AbstractPostgresDatabase;
import liquibase.exception.DatabaseException;
import liquibase.structure.core.Function;
import liquibase.structure.core.Schema;

import java.util.List;

/**
 * Reads stored functions.
 */
public class FunctionSnapshotGenerator extends RoutineSnapshotGenerator<Function> {

    public FunctionSnapshotGenerator() {
        super(Function.class, "function", "'FN', 'IF', 'TF', 'FS', 'FT', 'AF'", "'f', 'w'");
    }

    @Override
    protected Function create(String name) {
        return new Function().setName(name);
    }

    @Override
    protected void setArguments(Function function, String name, String arguments) {
        function.setFunctionName(name).setArguments(arguments);
    }

    @Override
    protected List<Function> read(Schema schema, Database database) throws DatabaseException {
        List<Function> functions = super.read(schema, database);
        if (database instanceof AbstractPostgresDatabase && database.getDatabaseMajorVersion() >= 11) {
            warnNotCaptured("custom aggregates", query(database, "SELECT p.proname AS name FROM pg_proc p JOIN pg_namespace n ON n.oid = p.pronamespace "
                    + "WHERE n.nspname = ? AND p.prokind = 'a' " + notInternal("pg_proc", "p.oid") + " ORDER BY 1", schemaName(schema, database)));
        }
        return functions;
    }
}
