package liquibase.util;

import liquibase.database.Database;
import liquibase.database.core.AbstractPostgresDatabase;
import liquibase.database.core.MSSQLDatabase;
import liquibase.database.core.MySQLDatabase;

import java.util.ArrayList;
import java.util.List;

/**
 * Splits SQL into words, quoted names, string literals and symbols, leaving out comments and white space. It knows just
 * enough about each database to not mistake the contents of comments and literals for code.
 */
public final class SqlTokens {

    public enum Type {WORD, QUOTED_NAME, STRING, SYMBOL}

    /**
     * @param text  the token as written, or for a quoted name the name without its quotes
     * @param start index of the first character in the SQL
     * @param end   index after the last character in the SQL
     */
    public record Token(Type type, String text, int start, int end) {

        public boolean isWord(String word) {
            return type == Type.WORD && text.equalsIgnoreCase(word);
        }

        public boolean isSymbol(char symbol) {
            return type == Type.SYMBOL && text.length() == 1 && text.charAt(0) == symbol;
        }

        public boolean isName() {
            return type == Type.WORD || type == Type.QUOTED_NAME;
        }
    }

    private final String sql;
    private final boolean mssql;
    private final boolean postgres;
    private final boolean mysql;
    private final List<Token> tokens = new ArrayList<>();
    private int position;

    private SqlTokens(String sql, Database database) {
        this.sql = sql;
        this.mssql = database instanceof MSSQLDatabase;
        this.postgres = database instanceof AbstractPostgresDatabase;
        this.mysql = database instanceof MySQLDatabase;
    }

    public static List<Token> of(String sql, Database database) {
        SqlTokens reader = new SqlTokens(sql, database);
        while (reader.position < sql.length()) {
            reader.next();
        }
        return reader.tokens;
    }

    public static String withoutFinalSemicolon(String sql) {
        String result = sql.stripTrailing();
        return result.endsWith(";") ? result.substring(0, result.length() - 1).stripTrailing() : result;
    }

    /**
     * @return the SQL with white space outside of names and literals reduced to what separates words, for comparing
     */
    public static String normalizeWhitespace(String sql, Database database) {
        String text = sql.replace("\r\n", "\n").replace('\r', '\n').trim();
        StringBuilder result = new StringBuilder();
        int position = 0;
        for (Token token : of(text, database)) {
            result.append(text.substring(position, token.start()).replaceAll("\\s+", " ")).append(text, token.start(), token.end());
            position = token.end();
        }
        return result.append(text.substring(position).replaceAll("\\s+", " ")).toString().trim();
    }

    private void next() {
        char c = sql.charAt(position);
        int start = position;
        if (Character.isWhitespace(c)) {
            position++;
        } else if (sql.startsWith("--", position) || (mysql && c == '#')) {
            int end = sql.indexOf('\n', position);
            position = end < 0 ? sql.length() : end;
        } else if (sql.startsWith("/*", position)) {
            skipBlockComment();
        } else if (c == '\'') {
            boolean escapes = mysql || (postgres && follows("E", start));
            position = endOfQuoted('\'', escapes);
            tokens.add(new Token(Type.STRING, sql.substring(start, position), start, position));
        } else if (c == '"' || (c == '`' && mysql)) {
            addQuotedName(c, start);
        } else if (c == '[' && mssql) {
            addQuotedName(']', start);
        } else if (isNameStart(c)) {
            while (position < sql.length() && isNamePart(sql.charAt(position))) {
                position++;
            }
            tokens.add(new Token(Type.WORD, sql.substring(start, position), start, position));
        } else {
            position++;
            tokens.add(new Token(Type.SYMBOL, String.valueOf(c), start, position));
        }
    }

    private boolean follows(String prefix, int start) {
        if (tokens.isEmpty()) {
            return false;
        }
        Token last = tokens.get(tokens.size() - 1);
        return last.end() == start && last.isWord(prefix);
    }

    private void addQuotedName(char close, int start) {
        position = endOfQuoted(close, false);
        String name = sql.substring(start + 1, Math.max(start + 1, position - 1)).replace("" + close + close, "" + close);
        tokens.add(new Token(Type.QUOTED_NAME, name, start, position));
    }

    /**
     * @return the index after the closing quote, where a doubled quote stands for the quote itself
     */
    private int endOfQuoted(char close, boolean backslashEscapes) {
        int i = position + 1;
        while (i < sql.length()) {
            char c = sql.charAt(i);
            if (c == '\\' && backslashEscapes) {
                i += 2;
            } else if (c == close) {
                if (i + 1 < sql.length() && sql.charAt(i + 1) == close) {
                    i += 2;
                } else {
                    return i + 1;
                }
            } else {
                i++;
            }
        }
        return sql.length();
    }

    private void skipBlockComment() {
        int depth = 0;
        while (position < sql.length()) {
            if (sql.startsWith("/*", position) && (depth == 0 || !mysql)) {
                depth++;
                position += 2;
            } else if (sql.startsWith("*/", position)) {
                depth--;
                position += 2;
                if (depth == 0) {
                    return;
                }
            } else {
                position++;
            }
        }
    }

    private boolean isNameStart(char c) {
        return Character.isLetter(c) || c == '_' || (mssql && (c == '@' || c == '#'));
    }

    private boolean isNamePart(char c) {
        // PostgreSQL allows a dollar sign in names too, but there it nearly always ends a $tag$
        return isNameStart(c) || Character.isDigit(c) || (c == '$' && !postgres);
    }
}
