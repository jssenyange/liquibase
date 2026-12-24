package liquibase.diff.output.changelog.portable;

import liquibase.database.Database;
import liquibase.database.core.MSSQLDatabase;
import liquibase.database.core.MySQLDatabase;
import liquibase.structure.core.Column;
import liquibase.util.SqlTokens;
import liquibase.util.SqlTokens.Token;
import liquibase.util.SqlTokens.Type;

import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Rewrites simple queries and conditions for another database. It only accepts what means the same on SQL Server,
 * PostgreSQL and MySQL, and gives up on everything else, so that nothing is ever converted into something that merely
 * looks right.
 */
public class PortableSql {

    private static final Set<String> KEYWORDS = Set.of("SELECT", "DISTINCT", "ALL", "FROM", "AS", "JOIN", "INNER", "LEFT", "RIGHT", "FULL", "OUTER",
            "CROSS", "ON", "WHERE", "AND", "OR", "NOT", "IN", "BETWEEN", "IS", "NULL", "LIKE", "EXISTS", "CASE", "WHEN", "THEN", "ELSE", "END",
            "GROUP", "BY", "HAVING", "UNION", "TRUE", "FALSE", "CURRENT_TIMESTAMP");
    private static final Set<String> FUNCTIONS = Set.of("COUNT", "SUM", "MIN", "MAX", "COALESCE", "NULLIF", "ABS", "UPPER", "LOWER");
    /** After these a name on its own is a condition, which SQL Server doesn't have. */
    private static final Set<String> BEFORE_CONDITION = Set.of("WHERE", "AND", "OR", "NOT", "ON", "WHEN", "HAVING");
    private static final Set<String> AFTER_CONDITION = Set.of("AND", "OR", "THEN", "WHERE", "GROUP", "ORDER", "HAVING", "UNION");
    private static final Set<String> CHARACTER_TYPES = Set.of("text", "varchar", "character", "bpchar", "char");
    private static final Set<String> LITERAL_TYPES = Set.of("text", "varchar", "character", "bpchar", "char", "date", "timestamp", "time");
    private static final Set<String> NUMBER_TYPES = Set.of("numeric", "integer", "bigint", "smallint", "double", "real");

    /**
     * What the names in the SQL can refer to.
     */
    public interface Names {
        /**
         * @return the exact name of a table or view that exists on the target, or null
         */
        String relation(String name);

        /**
         * @return the columns with this name, whatever their table
         */
        List<Column> columns(String name);

        boolean isBoolean(Column column);

        boolean isCharacter(Column column);

        /**
         * @return whether this is the schema or database that the changelog is for
         */
        boolean isOwnSchema(String name);
    }

    /** Thrown to give up. */
    private static class NotPortableException extends RuntimeException {
        NotPortableException(String reason) {
            super(reason, null, false, false);
        }
    }

    private final String sql;
    private final Database source;
    private final Database target;
    private final Names names;
    private final List<Token> tokens;
    private final Map<String, String> aliases = new HashMap<>();
    private final StringBuilder result = new StringBuilder();
    private int position;
    private int copied;
    /** The last thing written, for checks that depend on it. */
    private String previousWord = "";
    private Column previousColumn;
    private int previousStart = -1;
    private boolean previousIsLiteral;

    private PortableSql(String sql, Database source, Database target, Names names) {
        this.sql = sql;
        this.source = source;
        this.target = target;
        this.names = names;
        this.tokens = SqlTokens.of(sql, source);
    }

    /**
     * @return the query or condition for the target database, or null if it can't be converted safely
     */
    public static String convert(String sql, Database source, Database target, Names names) {
        try {
            PortableSql converter = new PortableSql(SqlTokens.withoutFinalSemicolon(sql), source, target, names);
            converter.findAliases();
            return converter.convert();
        } catch (NotPortableException e) {
            return null;
        }
    }

    private String convert() {
        checkSelectLists();
        while (position < tokens.size()) {
            Token token = tokens.get(position);
            if (token.type() == Type.STRING) {
                writeString(token);
            } else if (token.type() == Type.SYMBOL) {
                writeSymbol(token);
            } else {
                writeName(token);
            }
        }
        return result.toString().trim();
    }

    private static NotPortableException notPortable(String reason) {
        return new NotPortableException(reason);
    }

    private Token peek(int offset) {
        int index = position + offset;
        return index >= 0 && index < tokens.size() ? tokens.get(index) : null;
    }

    private boolean isSymbol(int offset, char symbol) {
        Token token = peek(offset);
        return token != null && token.isSymbol(symbol);
    }

    private boolean isWord(int offset, String word) {
        Token token = peek(offset);
        return token != null && token.isWord(word);
    }

    /**
     * Writes something in place of the next tokens, keeping the white space before them.
     */
    private void write(String text, int count) {
        Token first = tokens.get(position);
        String gap = sql.substring(copied, first.start());
        previousStart = result.length();
        if (!gap.isBlank()) {
            gap = " "; // a comment
        }
        result.append(gap);
        previousStart = result.length();
        result.append(text);
        position += count;
        copied = tokens.get(position - 1).end();
        previousWord = "";
        previousColumn = null;
        previousIsLiteral = false;
    }

    private void skip(int count) {
        // keeps the white space before the first one
        String gap = sql.substring(copied, tokens.get(position).start());
        result.append(gap.isBlank() ? gap : " ");
        position += count;
        copied = position < tokens.size() ? tokens.get(position).start() : sql.length();
    }

    /**
     * Collects the names that the query itself gives to columns and tables.
     */
    private void findAliases() {
        for (int i = 0; i < tokens.size(); i++) {
            Token token = tokens.get(i);
            if (token.isWord("AS") && i + 1 < tokens.size() && tokens.get(i + 1).isName()) {
                aliases.putIfAbsent(key(tokens.get(i + 1)), tokens.get(i + 1).text());
            }
            boolean afterRelation = i > 0 && (tokens.get(i - 1).isName() && names.relation(tokens.get(i - 1).text()) != null
                    || tokens.get(i - 1).isSymbol(')'));
            if (afterRelation && token.isName() && !isKeyword(token)) {
                aliases.putIfAbsent(key(token), token.text());
            }
        }
    }

    private static String key(Token token) {
        return token.text().toLowerCase(Locale.ROOT);
    }

    private static boolean isKeyword(Token token) {
        return token.type() == Type.WORD && KEYWORDS.contains(token.text().toUpperCase(Locale.ROOT));
    }

    /**
     * SQL Server can name a column with "name = value", which would be a comparison elsewhere.
     */
    private void checkSelectLists() {
        int depth = 0;
        Set<Integer> listsAt = new HashSet<>();
        int cases = 0;
        for (Token token : tokens) {
            if (token.isSymbol('(')) {
                depth++;
            } else if (token.isSymbol(')')) {
                listsAt.remove(depth);
                depth--;
            } else if (token.isWord("SELECT")) {
                listsAt.add(depth);
            } else if (token.isWord("FROM")) {
                listsAt.remove(depth);
            } else if (token.isWord("CASE")) {
                cases++;
            } else if (token.isWord("END")) {
                cases--;
            } else if (token.isSymbol('=') && cases == 0 && listsAt.contains(depth)) {
                throw notPortable("column name with =");
            }
        }
    }

    private void writeString(Token token) {
        String text = token.text();
        String value = text.substring(1, text.length() - 1);
        if (value.indexOf('\\') >= 0 && (source instanceof MySQLDatabase || previousWord.equals("LIKE"))) {
            throw notPortable("escape character");
        }
        if (previousWord.equals("LIKE") && value.indexOf('[') >= 0) {
            throw notPortable("character range");
        }
        if (target instanceof MySQLDatabase) {
            value = value.replace("\\", "\\\\");
        }
        boolean unicode = target instanceof MSSQLDatabase && value.chars().anyMatch(c -> c > 127);
        write((unicode ? "N'" : "'") + value + "'", 1);
        previousIsLiteral = true;
    }

    private void writeSymbol(Token token) {
        char symbol = token.text().charAt(0);
        if (symbol == ':' && isSymbol(1, ':')) {
            readCast();
            return;
        }
        if (symbol == '~' && isSymbol(1, '~')) {
            write("LIKE", 2);
            previousWord = "LIKE";
            return;
        }
        if (symbol == '!' && isSymbol(1, '~') && isSymbol(2, '~')) {
            write("NOT LIKE", 3);
            previousWord = "LIKE";
            return;
        }
        if (symbol == '(' && isParenthesizedNumber()) {
            // SQL Server puts every number in parentheses
            Column column = previousColumn;
            String operator = previousWord;
            skip(1);
            previousColumn = column;
            previousWord = operator;
            writeNumber();
            position++;
            copied = tokens.get(position - 1).end();
            return;
        }
        if (Character.isDigit(symbol)) {
            writeNumber();
            return;
        }
        if (symbol == '=' || symbol == '<' || symbol == '>' || (symbol == '!' && isSymbol(1, '='))) {
            writeComparison();
            return;
        }
        boolean known = switch (symbol) {
            case '(', ')', ',', '*', '-', '%' -> true;
            // joins text on SQL Server, and MySQL never rounds a division
            case '+' -> !(source instanceof MSSQLDatabase);
            default -> false;
        };
        if (!known) {
            throw notPortable("operator " + symbol);
        }
        String word = symbol == '(' ? previousWord : "";
        Column column = symbol == ')' && isParenthesizedColumn() ? previousColumn : null;
        write(token.text(), 1);
        previousWord = word;
        previousColumn = column;
    }

    /** Whether there is only a column between this parenthesis and the one it closes, as in (name)::text. */
    private boolean isParenthesizedColumn() {
        int first = -1;
        while (isSymbol(first - 1, '.')) {
            first -= 2;
        }
        Token before = peek(first - 2);
        return previousColumn != null && isSymbol(first - 1, '(') && (before == null || !before.isName() || isKeyword(before));
    }

    private boolean isParenthesizedNumber() {
        Token before = peek(-1);
        if (before != null && before.isName() && !isKeyword(before)) {
            return false; // the argument of a function
        }
        int i = 1;
        while (peek(i) != null && (Character.isDigit(peek(i).text().charAt(0)) || (i > 1 && isSymbol(i, '.')))) {
            i++;
        }
        return i > 1 && isSymbol(i, ')') && !previousWord.equals("IN");
    }

    private void writeNumber() {
        int count = 1;
        while (peek(count) != null && peek(count).start() == peek(count - 1).end()
                && (Character.isDigit(peek(count).text().charAt(0)) || isSymbol(count, '.'))) {
            count++;
        }
        String number = sql.substring(tokens.get(position).start(), tokens.get(position + count - 1).end());
        boolean comparedToBoolean = previousWord.equals("=") && previousColumn != null && names.isBoolean(previousColumn);
        if (comparedToBoolean && PortableTypes.isPostgres(target) && (number.equals("0") || number.equals("1"))) {
            number = number.equals("1") ? "TRUE" : "FALSE";
        }
        write(number, count);
    }

    private void writeComparison() {
        int count = 1;
        while (peek(count) != null && peek(count).start() == peek(count - 1).end() && (isSymbol(count, '=') || isSymbol(count, '>'))) {
            count++;
        }
        String operator = sql.substring(tokens.get(position).start(), tokens.get(position + count - 1).end());
        if (!Set.of("=", "<", ">", "<=", ">=", "<>", "!=").contains(operator)) {
            throw notPortable("operator " + operator);
        }
        if ((operator.equals("=") && isWord(count, "ANY")) || (operator.equals("<>") && isWord(count, "ALL"))) {
            writeList(operator.equals("="), count + 1);
            return;
        }
        Column column = previousColumn;
        write(operator.equals("!=") ? "<>" : operator, count);
        previousWord = "=";
        previousColumn = column;
    }

    /**
     * PostgreSQL shows an IN list as = ANY (ARRAY[...]).
     */
    private void writeList(boolean in, int offset) {
        write(in ? "IN (" : "NOT IN (", offset);
        int open = 0;
        while (isSymbol(0, '(')) {
            open++;
            skipSilently(1);
        }
        if (open == 0 || !isWord(0, "ARRAY") || !isSymbol(1, '[')) {
            throw notPortable("ANY");
        }
        skipSilently(2);
        while (!isSymbol(0, ']')) {
            Token token = peek(0);
            if (token == null) {
                throw notPortable("ANY");
            } else if (token.type() == Type.STRING) {
                writeString(token);
            } else if (token.isSymbol(':') && isSymbol(1, ':')) {
                readCast();
            } else if (Character.isDigit(token.text().charAt(0))) {
                writeNumber();
            } else if (token.isSymbol(',') || token.isSymbol('-')) {
                write(token.text(), 1);
            } else if (token.isSymbol('(') || token.isSymbol(')')) {
                skipSilently(1);
            } else {
                throw notPortable("ANY");
            }
        }
        skipSilently(1);
        while (open > 0) {
            if (isSymbol(0, ')')) {
                open--;
                skipSilently(1);
            } else if (isSymbol(0, ':') && isSymbol(1, ':')) {
                skipSilently(typeLength(2) + 2);
            } else {
                throw notPortable("ANY");
            }
        }
        result.append(')');
        previousWord = "";
        previousColumn = null;
    }

    private void skipSilently(int count) {
        position += count;
        copied = tokens.get(position - 1).end();
    }

    /**
     * @return how many tokens the type name at this offset has
     */
    private int typeLength(int offset) {
        int length = 0;
        while (peek(offset + length) != null && peek(offset + length).type() == Type.WORD
                && (length == 0 || Set.of("varying", "precision", "with", "without", "time", "zone").contains(key(peek(offset + length))))) {
            length++;
        }
        if (length == 0) {
            throw notPortable("cast");
        }
        if (isSymbol(offset + length, '(')) {
            while (!isSymbol(offset + length, ')')) {
                if (peek(offset + length) == null) {
                    throw notPortable("cast");
                }
                length++;
            }
            length++;
        }
        while (isSymbol(offset + length, '[')) {
            length += 2;
        }
        return length;
    }

    /**
     * PostgreSQL adds a cast to nearly every literal. Those can go, but one that converts something has to stay.
     */
    private void readCast() {
        int length = typeLength(2);
        String type = peek(2).text().toLowerCase(Locale.ROOT);
        String castOperand = result.substring(Math.max(0, previousStart));
        if (previousIsLiteral && NUMBER_TYPES.contains(type) && castOperand.matches("'-?[0-9.]+'")) {
            result.setLength(previousStart);
            result.append(castOperand, 1, castOperand.length() - 1);
        } else if (!(previousIsLiteral && LITERAL_TYPES.contains(type))
                && !(previousColumn != null && names.isCharacter(previousColumn) && CHARACTER_TYPES.contains(type))) {
            throw notPortable("cast");
        }
        skipSilently(length + 2);
    }

    private void writeName(Token token) {
        if (isKeyword(token)) {
            writeKeyword(token);
            return;
        }
        Token next = peek(1);
        boolean beforeString = next != null && next.type() == Type.STRING && next.start() == token.end();
        if (beforeString && ((source instanceof MSSQLDatabase && token.isWord("N")) || (source instanceof MySQLDatabase && token.text().startsWith("_")))) {
            String word = previousWord;
            skip(1);
            previousWord = word;
            return;
        }
        if (next != null && next.isSymbol('(') && !isAlias(token)) {
            if (token.type() != Type.WORD || !FUNCTIONS.contains(token.text().toUpperCase(Locale.ROOT))) {
                throw notPortable("function " + token.text());
            }
            write(token.text().toUpperCase(Locale.ROOT), 1);
            return;
        }
        writeReference();
    }

    private boolean isAlias(Token token) {
        return aliases.containsKey(key(token)) && names.relation(token.text()) == null;
    }

    private void writeKeyword(Token token) {
        String word = token.text().toUpperCase(Locale.ROOT);
        if (word.equals("FULL") && target instanceof MySQLDatabase) {
            throw notPortable("full join");
        }
        if (word.equals("IS") && !isWord(1, "NULL") && !(isWord(1, "NOT") && isWord(2, "NULL"))) {
            throw notPortable("IS");
        }
        if ((word.equals("TRUE") || word.equals("FALSE")) && target instanceof MSSQLDatabase) {
            if (!previousWord.equals("=")) {
                throw notPortable("boolean");
            }
            word = word.equals("TRUE") ? "1" : "0";
        }
        write(word, 1);
        previousWord = word;
    }

    private void writeReference() {
        int parts = 1;
        while (isSymbol(2 * parts - 1, '.') && peek(2 * parts) != null && (peek(2 * parts).isName() || isSymbol(2 * parts, '*'))) {
            parts++;
        }
        int first = 0;
        while (first < parts - 1 && names.isOwnSchema(peek(2 * first).text()) && !aliases.containsKey(key(peek(2 * first)))) {
            first++;
        }
        if (parts - first > 2) {
            throw notPortable("other schema");
        }
        Token last = peek(2 * (parts - 1));
        boolean everything = last.isSymbol('*');
        String before = previousWord;
        StringBuilder text = new StringBuilder();
        Column column = null;
        if (parts - first == 2) {
            text.append(relationOrAlias(peek(2 * first))).append('.');
            column = everything ? null : column(last);
            text.append(everything ? "*" : escape(column == null ? alias(last) : column.getName()));
        } else {
            String relation = names.relation(last.text());
            if (relation != null && !names.columns(last.text()).isEmpty() && !Set.of("FROM", "JOIN").contains(before)) {
                relation = null;
            }
            if (relation != null) {
                text.append(escape(relation));
            } else {
                boolean declares = before.equals("AS") || (aliases.containsKey(key(last)) && names.columns(last.text()).isEmpty());
                column = declares ? null : column(last);
                text.append(escape(column == null ? alias(last) : column.getName()));
            }
        }
        if (isWholeCondition(column, before, 2 * parts - 1)) {
            text.append(" = 1");
        }
        write(text.toString(), 2 * parts - 1);
        previousColumn = column;
        previousWord = before.equals("=") ? "" : previousWord;
    }

    /**
     * A true or false column can be a condition by itself, except on SQL Server.
     */
    private boolean isWholeCondition(Column column, String before, int length) {
        if (column == null || !names.isBoolean(column) || !(target instanceof MSSQLDatabase)) {
            return false;
        }
        Token next = peek(length);
        while (next != null && next.isSymbol(')')) {
            next = peek(++length);
        }
        boolean compared = next != null && (next.isSymbol('=') || next.isSymbol('<') || next.isSymbol('!') || next.isWord("IS") || next.isWord("IN"));
        if (compared) {
            return false;
        }
        int start = position - 1;
        while (start >= 0 && tokens.get(start).isSymbol('(')) {
            start--;
        }
        boolean starts = start < 0 || BEFORE_CONDITION.stream().anyMatch(tokens.get(start)::isWord);
        boolean ends = next == null || AFTER_CONDITION.stream().anyMatch(next::isWord);
        if (BEFORE_CONDITION.contains(before) && !(starts && ends)) {
            throw notPortable("boolean");
        }
        return starts && ends;
    }

    private String relationOrAlias(Token token) {
        String alias = aliases.get(key(token));
        if (alias != null) {
            return escape(alias);
        }
        String relation = names.relation(token.text());
        if (relation == null) {
            throw notPortable("name " + token.text());
        }
        return escape(relation);
    }

    private String alias(Token token) {
        String alias = aliases.get(key(token));
        if (alias == null) {
            throw notPortable("name " + token.text());
        }
        return alias;
    }

    private Column column(Token token) {
        List<Column> columns = names.columns(token.text());
        if (columns.isEmpty()) {
            return null;
        }
        if (columns.stream().map(Column::getName).distinct().count() > 1) {
            throw notPortable("name written in different ways");
        }
        if (columns.stream().map(names::isBoolean).distinct().count() > 1) {
            throw notPortable("name of columns with different types");
        }
        return columns.get(0);
    }

    private String escape(String name) {
        return target.escapeObjectName(name, Column.class);
    }
}
