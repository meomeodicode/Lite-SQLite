package lite.sqlite.cli;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

import lite.sqlite.server.queryengine.QueryEngine;

/**
 * What both shells do with typed text: split it into statements and pick the engine method for each.
 * Statements reach the engine as typed; only the whitespace around them is removed.
 */
public final class SqlInput {

    private static final Pattern FIRST_WORD = Pattern.compile("\\.?\\w*");
    private static final Pattern CREATE_INDEX = Pattern.compile("(?is)create\\s+(unique\\s+)?index\\b.*");

    /**
     * @param statements in order; parts that hold only whitespace and comments are left out
     * @param terminated length of the input up to and including its last statement-ending semicolon
     */
    private record Scan(List<String> statements, int terminated) {
    }

    private SqlInput() {
    }

    /** Every statement in {@code input}, including a last one with no semicolon. */
    public static List<String> split(String input) {
        return scan(input).statements();
    }

    /** How much of {@code input} is complete: the rest may still be continued by more text. */
    static int completeLength(String input) {
        return scan(input).terminated();
    }

    /** The statement with each comment replaced by a space, for deciding what it is. Never run this. */
    public static String code(String statement) {
        StringBuilder code = new StringBuilder();
        for (int i = 0; i < statement.length();) {
            int comment = commentEnd(statement, i);
            if (comment > i) {
                code.append(' ');
                i = comment;
            } else {
                int end = tokenEnd(statement, i);
                code.append(statement, i, end);
                i = end;
            }
        }
        return code.toString().strip();
    }

    /** The first word in lower case, with its leading dot if it has one; empty if there is none. */
    public static String verb(String statement) {
        var word = FIRST_WORD.matcher(code(statement));
        return word.lookingAt() ? word.group().toLowerCase(Locale.ROOT) : "";
    }

    /** Whether the shell should stop here. No SQL statement starts with these words. */
    public static boolean isExit(String statement) {
        return switch (verb(statement)) {
            case "exit", "quit", ".exit", ".quit" -> true;
            default -> false;
        };
    }

    public static boolean isCreateIndex(String statement) {
        return CREATE_INDEX.matcher(code(statement)).matches();
    }

    /** Sends the statement, unchanged, to the engine method for its kind. */
    public static TableDto run(QueryEngine engine, String statement) {
        if (verb(statement).equals("select")) {
            return engine.doQuery(statement);
        }
        return isCreateIndex(statement) ? engine.doCreateIndex(statement) : engine.doUpdate(statement);
    }

    private static Scan scan(String input) {
        List<String> statements = new ArrayList<>();
        int start = 0;
        for (int i = 0; i < input.length();) {
            if (input.charAt(i) == ';') {
                add(statements, input.substring(start, i));
                start = ++i;
            } else {
                int comment = commentEnd(input, i);
                i = comment > i ? comment : tokenEnd(input, i);
            }
        }
        add(statements, input.substring(start));
        return new Scan(statements, start);
    }

    private static void add(List<String> statements, String part) {
        if (!code(part).isEmpty()) {
            statements.add(part.strip());
        }
    }

    /** The end of the comment starting at {@code i}, or {@code i} if none starts there. */
    private static int commentEnd(String sql, int i) {
        if (sql.startsWith("/*", i)) {
            int close = sql.indexOf("*/", i + 2);
            return close < 0 ? sql.length() : close + 2;
        }
        // As in MySQL, "--" starts a comment only before a space or a line end: 1--1 is arithmetic.
        if (sql.charAt(i) == '#' || sql.startsWith("--", i) && (i + 2 == sql.length() || sql.charAt(i + 2) <= ' ')) {
            int newline = sql.indexOf('\n', i);
            return newline < 0 ? sql.length() : newline;
        }
        return i;
    }

    /** The end of the quoted text starting at {@code i}, or of the single character there. */
    private static int tokenEnd(String sql, int i) {
        char quote = sql.charAt(i);
        if (quote != '\'' && quote != '"' && quote != '`') {
            return i + 1;
        }
        for (int j = i + 1; j < sql.length(); j++) {
            if (sql.charAt(j) == quote) {
                return j + 1; // a doubled quote simply starts the next quoted part
            }
            if (sql.charAt(j) == '\\' && quote != '`') {
                j++;
            }
        }
        return sql.length();
    }
}
