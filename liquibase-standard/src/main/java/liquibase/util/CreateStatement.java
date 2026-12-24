package liquibase.util;

import liquibase.database.Database;
import liquibase.util.SqlTokens.Token;

import java.util.List;
import java.util.Set;

/**
 * Finds the name of the object, and for a trigger the name of its table, in the text of a CREATE statement, so that they
 * can be written differently without touching the rest of the statement.
 */
public final class CreateStatement {

    private static final Set<String> KINDS = Set.of("PROCEDURE", "PROC", "FUNCTION", "TRIGGER", "VIEW");

    private final String sql;
    /** What is between CREATE and the kind of object, such as OR REPLACE. */
    private final Range modifiers;
    private final Range name;
    private final Range table;

    private record Range(int start, int end) {
    }

    private CreateStatement(String sql, Range modifiers, Range name, Range table) {
        this.sql = sql;
        this.modifiers = modifiers;
        this.name = name;
        this.table = table;
    }

    public static CreateStatement parse(String sql, Database database) {
        List<Token> tokens = SqlTokens.of(sql, database);
        int kind = 0;
        while (kind < tokens.size() && !isKind(tokens.get(kind))) {
            kind++;
        }
        Range name = qualifiedName(tokens, kind + 1);
        Range table = null;
        if (name != null && tokens.get(kind).isWord("TRIGGER")) {
            for (int i = kind + 1; i < tokens.size(); i++) {
                if (tokens.get(i).isWord("ON") && tokens.get(i).start() >= name.end()) {
                    table = qualifiedName(tokens, i + 1);
                    break;
                }
            }
        }
        Range modifiers = name != null && tokens.get(0).isWord("CREATE") ? new Range(tokens.get(0).end(), tokens.get(kind).start()) : null;
        return new CreateStatement(sql, modifiers, name, table);
    }

    private static boolean isKind(Token token) {
        return token.type() == SqlTokens.Type.WORD && KINDS.contains(token.text().toUpperCase());
    }

    private static Range qualifiedName(List<Token> tokens, int first) {
        if (first >= tokens.size() || !tokens.get(first).isName()) {
            return null;
        }
        int last = first;
        while (last + 2 < tokens.size() && tokens.get(last + 1).isSymbol('.') && tokens.get(last + 2).isName()) {
            last += 2;
        }
        return new Range(tokens.get(first).start(), tokens.get(last).end());
    }

    /**
     * @return everything after the name, or null if this isn't a statement with a name
     */
    public String afterName() {
        return name == null ? null : sql.substring(name.end());
    }

    /**
     * @return the name and everything after it, or null if this isn't a statement with a name
     */
    public String fromName() {
        return name == null ? null : sql.substring(name.start());
    }

    /**
     * @return the statement as SQL Server's CREATE OR ALTER, which works whether or not the object exists
     */
    public String createOrAlter() {
        return modifiers == null ? sql : sql.substring(0, modifiers.start()) + " OR ALTER " + sql.substring(modifiers.end());
    }

    /**
     * @param newName  the name to use, quoted and qualified as needed
     * @param newTable the table name to use for a trigger, or null to leave it
     */
    public String withNames(String newName, String newTable) {
        StringBuilder result = new StringBuilder(sql);
        if (table != null && newTable != null) {
            result.replace(table.start(), table.end(), newTable);
        }
        if (name != null) {
            result.replace(name.start(), name.end(), newName);
        }
        return result.toString();
    }
}
