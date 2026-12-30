package lite.sqlite.server.parser;
import org.antlr.v4.runtime.BaseErrorListener;
import org.antlr.v4.runtime.CharStream;
import org.antlr.v4.runtime.CharStreams;
import org.antlr.v4.runtime.CommonTokenStream;
import org.antlr.v4.runtime.RecognitionException;
import org.antlr.v4.runtime.Recognizer;
import org.antlr.v4.runtime.Token;
import org.apache.shardingsphere.sql.parser.autogen.MySQLStatementParser;
import org.apache.shardingsphere.sql.parser.mysql.parser.MySQLLexer;

import lite.sqlite.server.Parser;
import lite.sqlite.server.model.domain.commands.QueryData;

/**
 * Parses exactly one supported statement. The constructor throws {@link IllegalArgumentException}
 * on anything else, so a statement that was only partly understood never reaches the engine.
 */
public class ParserImpl implements Parser {

    /** Supported statements need two levels; ANTLR runs out of stack or heap on thousands. */
    private static final int MAX_PARENTHESES = 32;

    /** ANTLR's default listeners print a syntax error and carry on with a guess. */
    private static final BaseErrorListener FAIL = new BaseErrorListener() {
        @Override
        public void syntaxError(Recognizer<?, ?> recognizer, Object offendingSymbol, int line,
                int charPositionInLine, String message, RecognitionException cause) {
            throw new IllegalArgumentException("Syntax error at line " + line + ":" + charPositionInLine
                    + ": " + message);
        }
    };

    private final Object command;

    public ParserImpl(String sql) {
        CharStream input = CharStreams.fromString(sql);
        MySQLLexer lexer = new MySQLLexer(input);
        lexer.removeErrorListeners();
        lexer.addErrorListener(FAIL);
        CommonTokenStream tokens = new CommonTokenStream(lexer);
        MySQLStatementParser parser = new MySQLStatementParser(tokens);
        parser.removeErrorListeners();
        parser.addErrorListener(FAIL);

        tokens.fill();
        checkTokens(tokens);
        MySQLStatementParser.ExecuteContext execute;
        try {
            execute = parser.execute();
        } catch (StackOverflowError e) {
            throw new IllegalArgumentException("SQL is nested too deeply");
        }
        // The grammar's execute rule may stop after ';' without reaching the end of the input.
        if (tokens.LA(1) != Token.EOF) {
            throw new IllegalArgumentException("Only one statement per call; found more after ';'");
        }
        command = new StatementReader(input).read(execute);
    }

    /** What must be refused before parsing: hidden code, and input that ANTLR cannot afford to parse. */
    private static void checkTokens(CommonTokenStream tokens) {
        int depth = 0;
        int previous = Token.INVALID_TYPE;
        for (Token token : tokens.getTokens()) {
            if (token.getChannel() != Token.DEFAULT_CHANNEL) {
                // The parser skips comments, but MySQL runs what is inside /*! ... */.
                if (token.getText().startsWith("/*!")) {
                    throw new IllegalArgumentException("Unsupported SQL: version comment " + token.getText());
                }
                continue;
            }
            int type = token.getType();
            switch (type) {
                case MySQLStatementParser.LP_ -> {
                    if (++depth > MAX_PARENTHESES) {
                        throw new IllegalArgumentException("SQL is nested too deeply");
                    }
                }
                case MySQLStatementParser.RP_ -> depth--;
                // No supported statement uses these, and long chains of them exhaust the parser.
                case MySQLStatementParser.NOT, MySQLStatementParser.NOT_, MySQLStatementParser.TILDE_,
                        MySQLStatementParser.BINARY, MySQLStatementParser.CASE ->
                    throw new IllegalArgumentException("Unsupported SQL: " + token.getText());
                case MySQLStatementParser.PLUS_, MySQLStatementParser.MINUS_ -> {
                    if (previous == MySQLStatementParser.PLUS_ || previous == MySQLStatementParser.MINUS_) {
                        throw new IllegalArgumentException("Unsupported SQL: more than one sign in a row");
                    }
                }
                default -> { }
            }
            previous = type;
        }
    }

    /** The query, or null if the statement is not a SELECT. */
    @Override
    public QueryData queryCmd() {
        return command instanceof QueryData query ? query : null;
    }

    @Override
    public Object updateCmd() {
        return command;
    }

    @Override
    public Object indexCmd() {
        return command;
    }
}
