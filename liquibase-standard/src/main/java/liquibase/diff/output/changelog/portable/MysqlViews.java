package liquibase.diff.output.changelog.portable;

import liquibase.database.core.MySQLDatabase;
import liquibase.structure.core.View;
import liquibase.util.SqlTokens;

import java.util.List;

/**
 * MySQL puts the name of the database in front of every table in the source of a view. Kept that way, a view that is
 * created somewhere else would still read from the original database.
 */
public final class MysqlViews {

    private MysqlViews() {
    }

    /**
     * @return the view's definition without the name of the database that the view itself is in
     */
    public static String definitionWithoutOwnCatalog(View view) {
        String definition = view.getDefinition();
        String catalog = view.getSchema() == null ? null : view.getSchema().getCatalogName();
        if (definition == null || catalog == null) {
            return definition;
        }
        List<SqlTokens.Token> tokens = SqlTokens.of(definition, new MySQLDatabase());
        StringBuilder result = new StringBuilder(definition);
        for (int i = tokens.size() - 3; i >= 0; i--) {
            boolean qualifier = tokens.get(i).isName() && tokens.get(i).text().equals(catalog) && tokens.get(i + 1).isSymbol('.')
                    && tokens.get(i + 2).isName() && (i == 0 || !tokens.get(i - 1).isSymbol('.'));
            if (qualifier) {
                result.delete(tokens.get(i).start(), tokens.get(i + 2).start());
            }
        }
        return result.toString();
    }
}
