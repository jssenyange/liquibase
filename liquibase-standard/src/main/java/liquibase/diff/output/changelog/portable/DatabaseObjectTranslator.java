package liquibase.diff.output.changelog.portable;

import java.util.List;

/**
 * Drafts the SQL of an object that is written in SQL, such as a trigger, for another type of database. Implementations are
 * found through the service locator. None is part of Liquibase itself, because they send the SQL to a service.
 */
public interface DatabaseObjectTranslator {

    /**
     * Something that the object uses.
     *
     * @param kind   what it is, such as "table"
     * @param name   its name on the target database
     * @param source its definition on the source database
     * @param target its definition on the target database, or null if it isn't known yet
     */
    record Definition(String kind, String name, String source, String target) {
    }

    /**
     * @param kind           what the object is, such as "trigger"
     * @param name           the name it has to get, which can differ from the one in the source
     * @param table          the table that a trigger or check constraint belongs to, or null
     * @param replaces       whether the object can exist already, with an older definition
     * @param sql            how the object is created on the source database
     * @param sourceDatabase the type of database it comes from, such as "mssql"
     * @param targetDatabase the type of database it is for
     * @param uses           what it uses. Never contains rows, connection details or credentials.
     */
    record Request(String kind, String name, String table, boolean replaces, String sql, String sourceDatabase, String targetDatabase, List<Definition> uses) {
    }

    /**
     * @param statements what to run, or an empty list if there is no equivalent
     * @param notes      what behaves differently, or why there is no equivalent
     * @param model      who wrote it
     */
    record Translation(List<String> statements, List<String> notes, String model) {
    }

    /**
     * @return where the SQL is sent, in words
     */
    String getName();

    /**
     * @throws TranslationException if there is no usable answer
     */
    Translation translate(Request request, String model) throws TranslationException;

    class TranslationException extends Exception {
        private final boolean permanent;

        /**
         * @param permanent whether other requests would fail in the same way, for example because there are no credentials
         */
        public TranslationException(String message, boolean permanent, Throwable cause) {
            super(message, cause);
            this.permanent = permanent;
        }

        public boolean isPermanent() {
            return permanent;
        }
    }
}
