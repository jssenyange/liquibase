package liquibase.diff.output.changelog.portable;

import liquibase.database.Database;
import liquibase.database.core.MSSQLDatabase;
import liquibase.database.core.MySQLDatabase;
import liquibase.util.SqlTokens;
import liquibase.util.SqlTokens.Token;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Accepts SQL that somebody else wrote for an object only if it creates that object, and nothing but that object and the
 * helpers it needs. It can't tell whether the SQL is right.
 */
final class TranslationCheck {

    private static final Set<String> KINDS = Set.of("FUNCTION", "PROCEDURE", "PROC", "TRIGGER", "VIEW", "TYPE", "DOMAIN");
    private static final Set<String> MODIFIERS = Set.of("OR", "REPLACE", "ALTER");
    /** None of these belongs in a view, type or condition. SQL Server runs what follows without a semicolon in between. */
    private static final Set<String> OTHER_STATEMENTS = Set.of("DROP", "DELETE", "INSERT", "EXEC", "EXECUTE", "TRUNCATE", "GRANT", "REVOKE", "ALTER", "MERGE", "CREATE");
    private static final Pattern BATCH_SEPARATOR = Pattern.compile("(?im)^\\s*GO\\s*;?\\s*$");

    /** Doesn't match in the middle of a name, which can have dollar signs too. */
    private static final Pattern DOLLAR_TAG = Pattern.compile("(?<![\\w$])\\$([A-Za-z_]\\w*)?\\$");

    private final ObjectKind kind;
    private final String name;
    private final String table;
    private final boolean replaces;
    private final Database database;
    private final Set<String> otherNames;
    private boolean createsObject;

    private TranslationCheck(ObjectKind kind, String name, String table, boolean replaces, Database database, Set<String> otherNames) {
        this.kind = kind;
        this.name = name;
        this.table = table;
        this.replaces = replaces;
        this.database = database;
        this.otherNames = otherNames;
    }

    /**
     * @param otherNames the names of all known objects in lower case, which a helper can't have
     * @return why the statements can't be used, or null if they can
     */
    static String findProblem(ChangeTarget target, List<String> statements, Database database, Set<String> otherNames) {
        String name = target.getName() == null ? target.getRelationName() : target.getName();
        TranslationCheck check = new TranslationCheck(target.getKind(), name, target.getTableName(), target.getAction() == ChangeTarget.Action.REPLACE, database, otherNames);
        if (statements.isEmpty()) {
            return "there is no SQL";
        }
        for (String statement : statements) {
            String problem = check.findProblem(statement);
            if (problem != null) {
                return problem;
            }
        }
        return check.createsObject ? null : "it doesn't create " + target.describe();
    }

    private String findProblem(String sql) {
        if (database instanceof MSSQLDatabase && BATCH_SEPARATOR.matcher(sql).find()) {
            return "it has the batch separator GO";
        }
        String statement = SqlTokens.withoutFinalSemicolon(sql);
        List<Token> tokens = PortableTypes.isPostgres(database) ? withWholeBodies(statement) : SqlTokens.of(statement, database);
        if (tokens.isEmpty()) {
            return "a statement is empty";
        } else if (database instanceof MySQLDatabase && hasHiddenCode(statement, tokens)) {
            return "it has something that looks like a comment, but that MySQL runs";
        } else if (tokens.get(0).isWord("CREATE")) {
            return checkCreate(tokens);
        } else if (tokens.get(0).isWord("ALTER") && kind == ObjectKind.CHECK_CONSTRAINT) {
            return checkConstraint(tokens);
        } else if (tokens.get(0).isWord("DROP") && replaces && kind != ObjectKind.CHECK_CONSTRAINT) {
            return checkDrop(tokens);
        }
        return "it does more than create the object, starting with " + tokens.get(0).text();
    }

    /**
     * @return the tokens, with each $tag$ body as one string. Usually its contents are read as code, which would look like
     * more statements here.
     */
    private List<Token> withWholeBodies(String sql) {
        List<Token> result = new ArrayList<>();
        int position = 0;
        Matcher tag = DOLLAR_TAG.matcher(sql);
        while (true) {
            String rest = sql.substring(position);
            int offset = position;
            int start = -1;
            int end = -1;
            for (Token token : SqlTokens.of(rest, database)) {
                int at = offset + token.start();
                if (token.isSymbol('$') && tag.find(at) && tag.start() == at) {
                    int close = sql.indexOf(tag.group(), tag.end());
                    if (close > 0) {
                        start = at;
                        end = close + tag.group().length();
                        break;
                    }
                }
                result.add(token);
            }
            if (start < 0) {
                return result;
            }
            result.add(new Token(SqlTokens.Type.STRING, sql.substring(start, end), start, end));
            position = end;
        }
    }

    /**
     * MySQL runs what is in a comment that starts with an exclamation mark, and needs white space after two dashes.
     */
    private static boolean hasHiddenCode(String sql, List<Token> tokens) {
        StringBuilder comments = new StringBuilder();
        int position = 0;
        for (Token token : tokens) {
            comments.append(sql, position, token.start()).append('\n');
            position = token.end();
        }
        comments.append(sql.substring(position));
        return comments.indexOf("/*!") >= 0 || comments.indexOf("/*M!") >= 0
                || comments.toString().replaceAll("(?s)/\\*.*?\\*/", " ").replaceAll("(?m)(#|--(\\s|$)).*$", "").contains("--");
    }

    private String checkCreate(List<Token> tokens) {
        int position = 1;
        while (position < tokens.size() && MODIFIERS.contains(word(tokens.get(position)))) {
            position++;
        }
        String type = position < tokens.size() ? word(tokens.get(position)) : "";
        if (!KINDS.contains(type)) {
            return "it creates something else, a " + type.toLowerCase(Locale.ROOT);
        }
        int last = lastOfName(tokens, position + 1);
        if (last < 0) {
            return "a " + type.toLowerCase(Locale.ROOT) + " has no name, or one in another schema";
        }
        String created = tokens.get(last).text();
        if (created.equalsIgnoreCase(name) && isExpected(type)) {
            createsObject = true;
        } else if (!isHelper(created)) {
            return "it creates something else, " + created;
        }
        if (type.equals("TRIGGER") && !isOnTable(tokens, last)) {
            return "the trigger " + created + " is on another table";
        }
        return hasOtherStatements(tokens, type) ? "it has a second statement after the one that creates " + created : null;
    }

    private boolean isExpected(String type) {
        return switch (kind) {
            case FUNCTION -> type.equals("FUNCTION");
            case PROCEDURE -> type.startsWith("PROC");
            case TRIGGER -> type.equals("TRIGGER");
            case VIEW -> type.equals("VIEW");
            case TYPE -> type.equals("TYPE") || type.equals("DOMAIN");
            default -> false;
        };
    }

    private boolean isHelper(String created) {
        String helper = created.toLowerCase(Locale.ROOT);
        return helper.startsWith(name.toLowerCase(Locale.ROOT) + "_") && !otherNames.contains(helper);
    }

    private boolean isOnTable(List<Token> tokens, int from) {
        for (int i = from + 1; i + 1 < tokens.size(); i++) {
            if (tokens.get(i).isWord("ON")) {
                int last = lastOfName(tokens, i + 1);
                return last > 0 && tokens.get(last).text().equalsIgnoreCase(table);
            }
        }
        return false;
    }

    private boolean hasOtherStatements(List<Token> tokens, String type) {
        boolean noBody = Set.of("VIEW", "TYPE", "DOMAIN").contains(type);
        if (noBody && hasOtherStatement(tokens, 2)) {
            return true;
        }
        int separator = 0;
        while (separator < tokens.size() && !tokens.get(separator).isSymbol(';')) {
            separator++;
        }
        if (separator == tokens.size()) {
            return false;
        } else if (noBody || PortableTypes.isPostgres(database)) {
            return true; // PostgreSQL has the body in a string
        } else if (database instanceof MySQLDatabase) {
            boolean hasBlock = tokens.subList(0, separator).stream().anyMatch(token -> token.isWord("BEGIN"));
            Token last = tokens.get(tokens.size() - 1);
            Token beforeLast = tokens.get(tokens.size() - 2);
            return !hasBlock || !(last.isWord("END") || (beforeLast.isWord("END") && last.isName() && !Set.of("IF", "CASE", "LOOP", "WHILE", "REPEAT").contains(word(last))));
        }
        return false; // the rest belongs to the body on SQL Server
    }

    private static boolean hasOtherStatement(List<Token> tokens, int from) {
        return tokens.stream().skip(from).anyMatch(token -> token.type() == SqlTokens.Type.WORD && OTHER_STATEMENTS.contains(word(token)))
                || tokens.stream().anyMatch(token -> token.isSymbol(';'));
    }

    /** ALTER TABLE t ADD CONSTRAINT c CHECK (...), or DROP for one that is replaced. */
    private String checkConstraint(List<Token> tokens) {
        int last = tokens.size() > 1 && tokens.get(1).isWord("TABLE") ? lastOfName(tokens, 2) : -1;
        if (last < 0 || !tokens.get(last).text().equalsIgnoreCase(table)) {
            return "it changes another table";
        }
        int position = last + 1;
        boolean drops = isWord(tokens, position, "DROP");
        if (drops ? !replaces || !(isWord(tokens, position + 1, "CONSTRAINT") || isWord(tokens, position + 1, "CHECK"))
                : !isWord(tokens, position, "ADD") || !isWord(tokens, position + 1, "CONSTRAINT")) {
            return "it does more to the table than add the constraint";
        }
        position += 2;
        if (drops && isWord(tokens, position, "IF") && isWord(tokens, position + 1, "EXISTS")) {
            position += 2;
        }
        if (position >= tokens.size() || !tokens.get(position).text().equalsIgnoreCase(name)) {
            return "it adds something else";
        }
        position++;
        if (drops) {
            return position == tokens.size() ? null : "it does more than drop the constraint";
        }
        if (!isWord(tokens, position, "CHECK") || hasOtherStatement(tokens, position)) {
            return "it adds something else than a condition";
        }
        int depth = 0;
        do {
            position++;
            if (position >= tokens.size()) {
                return "the condition is incomplete";
            }
            depth += tokens.get(position).isSymbol('(') ? 1 : tokens.get(position).isSymbol(')') ? -1 : 0;
        } while (depth > 0);
        if (position + 1 < tokens.size() || !tokens.get(position).isSymbol(')')) {
            return "there is more after the condition";
        }
        createsObject = true;
        return null;
    }

    private String checkDrop(List<Token> tokens) {
        int position = 2;
        if (tokens.size() < 3 || !KINDS.contains(word(tokens.get(1)))) {
            return "it drops something else";
        }
        if (isWord(tokens, position, "IF") && isWord(tokens, position + 1, "EXISTS")) {
            position += 2;
        }
        int last = lastOfName(tokens, position);
        String dropped = last < 0 ? "" : tokens.get(last).text();
        if (!(dropped.equalsIgnoreCase(name) && isExpected(word(tokens.get(1)))) && !isHelper(dropped)) {
            return "it drops something else, " + dropped;
        }
        return hasOtherStatement(tokens, 1) || tokens.stream().anyMatch(token -> token.isWord("CASCADE")) ? "it does more than drop " + dropped : null;
    }

    /**
     * @return the position of the last part of a name in the default schema, or -1
     */
    private int lastOfName(List<Token> tokens, int first) {
        if (first >= tokens.size() || !tokens.get(first).isName()) {
            return -1;
        }
        if (first + 2 < tokens.size() && tokens.get(first + 1).isSymbol('.') && tokens.get(first + 2).isName()) {
            String schema = database instanceof MSSQLDatabase ? "dbo" : PortableTypes.isPostgres(database) ? "public" : null;
            boolean more = first + 3 < tokens.size() && tokens.get(first + 3).isSymbol('.');
            return !more && tokens.get(first).text().equalsIgnoreCase(schema) ? first + 2 : -1;
        }
        return first;
    }

    private static boolean isWord(List<Token> tokens, int position, String word) {
        return position < tokens.size() && tokens.get(position).isWord(word);
    }

    private static String word(Token token) {
        return token.type() == SqlTokens.Type.WORD ? token.text().toUpperCase(Locale.ROOT) : "";
    }
}
