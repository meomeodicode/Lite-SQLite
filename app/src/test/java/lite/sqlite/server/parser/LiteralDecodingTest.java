package lite.sqlite.server.parser;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;

import lite.sqlite.server.model.domain.commands.DeleteData;
import lite.sqlite.server.model.domain.commands.InsertData;
import lite.sqlite.server.model.domain.commands.UpdateData;

/** Spec 003 S2.1: a string literal is decoded once, by MySQL's rules, the same way in every clause. */
@DisplayName("String literal decoding")
class LiteralDecodingTest {

    /** The text between the quotes as typed, and the string it stands for. */
    private static final Map<String, String> CASES = new LinkedHashMap<>();
    static {
        CASES.put("", "");
        CASES.put("''", "'");
        CASES.put("''''", "''");
        CASES.put("''hi''", "'hi'");
        CASES.put("  pad  ", "  pad  ");
        CASES.put("a\\'b", "a'b");
        CASES.put("a\\\"b", "a\"b");
        CASES.put("a\"b", "a\"b");
        CASES.put("a\"\"b", "a\"\"b");
        CASES.put("a\\\\b", "a\\b");
        CASES.put("\\\\", "\\");
        CASES.put("\\\\n", "\\n");
        CASES.put("\\\\''", "\\'");
        CASES.put("\\0", "\0");
        CASES.put("\\b", "\b");
        CASES.put("\\n", "\n");
        CASES.put("\\r", "\r");
        CASES.put("\\t", "\t");
        CASES.put("\\Z", "\u001a");
        CASES.put("\\z", "z");
        CASES.put("\\N", "N");
        CASES.put("\\B\\R\\T", "BRT");
        CASES.put("\\x", "x");
        CASES.put("\\é", "é");
        CASES.put("\\\uD83D\uDE00", "\uD83D\uDE00");
        CASES.put("100\\%", "100\\%");
        CASES.put("a\\_b", "a\\_b");
    }

    @Test
    @DisplayName("INSERT, UPDATE SET and every WHERE read a literal the same way")
    void sameInEveryClause() {
        assertAll(CASES.entrySet().stream().map(entry -> (Executable) () -> {
            String literal = "'" + entry.getKey() + "'";
            String expected = entry.getValue();

            InsertData insert = (InsertData) parse("INSERT INTO t (a) VALUES (" + literal + ")");
            UpdateData update = (UpdateData) parse("UPDATE t SET a = " + literal + " WHERE b = " + literal);
            DeleteData delete = (DeleteData) parse("DELETE FROM t WHERE a = " + literal);
            Object select = new ParserImpl("SELECT * FROM t WHERE a = " + literal).queryCmd()
                    .getPredicate().getTerms().get(0).getRhsConstant().getVal();

            assertEquals(List.of(expected, expected, expected, expected, expected), List.of(
                    insert.getValues().get(0).getVal(),
                    update.getValues().get(0).getVal(),
                    update.getPredicate().getTerms().get(0).getRhsConstant().getVal(),
                    delete.getPredicate().get(0).getTerms().get(0).getRhsConstant().getVal(),
                    select), "literal " + literal);
        }));
    }

    private static Object parse(String sql) {
        return new ParserImpl(sql).updateCmd();
    }
}
