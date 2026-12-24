package liquibase.snapshot.jvm;

import liquibase.structure.core.StoredProcedure;

/**
 * Reads stored procedures.
 */
public class StoredProcedureSnapshotGenerator extends RoutineSnapshotGenerator<StoredProcedure> {

    public StoredProcedureSnapshotGenerator() {
        super(StoredProcedure.class, "procedure", "'P', 'PC'", "'p'");
    }

    @Override
    protected StoredProcedure create(String name) {
        return new StoredProcedure().setName(name);
    }

    @Override
    protected void setArguments(StoredProcedure procedure, String name, String arguments) {
        procedure.setProcedureName(name).setArguments(arguments);
    }
}
