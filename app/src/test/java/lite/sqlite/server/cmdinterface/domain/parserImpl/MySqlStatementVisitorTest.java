package lite.sqlite.server.cmdinterface.domain.parserImpl;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import lite.sqlite.server.model.domain.clause.ComparisonOperator;
import lite.sqlite.server.model.domain.clause.DBConstant;
import lite.sqlite.server.model.domain.clause.DBPredicate;
import lite.sqlite.server.model.domain.clause.DBTerm;
import lite.sqlite.server.model.domain.commands.CreateIndexData;
import lite.sqlite.server.model.domain.commands.CreateTableData;
import lite.sqlite.server.model.domain.commands.DeleteData;
import lite.sqlite.server.model.domain.commands.InsertData;
import lite.sqlite.server.model.domain.commands.QueryData;
import lite.sqlite.server.model.domain.commands.UpdateData;
import lite.sqlite.server.parser.ParserImpl;

/** Spec 003 slice 1: the parser accepts only the supported statement shapes and throws on the rest. */
@DisplayName("SQL parser")
class MySqlStatementVisitorTest {

    private static Object parse(String sql) {
        return new ParserImpl(sql).updateCmd();
    }

    private static List<Object> values(List<DBConstant> constants) {
        return constants.stream().map(DBConstant::getVal).toList();
    }

    private static void assertTerm(DBPredicate predicate, String column, ComparisonOperator operator, Object value) {
        assertEquals(1, predicate.getTerms().size(), "one term");
        DBTerm term = predicate.getTerms().get(0);
        assertEquals(column, term.getLhsField());
        assertEquals(operator, term.getOperator());
        assertEquals(value, term.getRhsConstant().getVal());
    }

    @Test
    @DisplayName("SELECT: star, column list, and each WHERE operator")
    void select() {
        QueryData star = new ParserImpl("SELECT * FROM t").queryCmd();
        assertEquals("t", star.getTable());
        assertTrue(star.getSelectAll());
        assertTrue(star.getPredicate().isEmpty());

        QueryData list = new ParserImpl("select id, name from t where id > -5;").queryCmd();
        assertEquals(List.of("id", "name"), list.getFields());
        assertEquals(false, list.getSelectAll());
        assertTerm(list.getPredicate(), "id", ComparisonOperator.GREATER_THAN, -5);

        assertTerm(new ParserImpl("SELECT * FROM t WHERE id < +5").queryCmd().getPredicate(),
                "id", ComparisonOperator.LESS_THAN, 5);
        assertTerm(new ParserImpl("SELECT * FROM t WHERE name = 'a = b > c'").queryCmd().getPredicate(),
                "name", ComparisonOperator.EQUALS, "a = b > c");
        assertTerm(new ParserImpl("SELECT * FROM t WHERE name > 'n5'").queryCmd().getPredicate(),
                "name", ComparisonOperator.GREATER_THAN, "n5");
    }

    @Test
    @DisplayName("INSERT, UPDATE and DELETE")
    void writes() {
        InsertData insert = (InsertData) parse("INSERT INTO t (id, name) VALUES (-2147483648, 'x;y');");
        assertEquals("t", insert.getTableName());
        assertEquals(List.of("id", "name"), insert.getFields());
        assertEquals(List.of(Integer.MIN_VALUE, "x;y"), values(insert.getValues()));

        UpdateData update = (UpdateData) parse("UPDATE assets SET name = 'where set', id = 2147483647 WHERE id = 1");
        assertEquals("assets", update.getTableName());
        assertEquals(List.of("name", "id"), update.getFields());
        assertEquals(List.of("where set", Integer.MAX_VALUE), values(update.getValues()));
        assertTerm(update.getPredicate(), "id", ComparisonOperator.EQUALS, 1);
        assertTrue(((UpdateData) parse("UPDATE t SET id = 1")).getPredicate().isEmpty());

        DeleteData delete = (DeleteData) parse("DELETE FROM t WHERE id = 1 -- a comment");
        assertEquals("t", delete.getTableName());
        assertTerm(delete.getPredicate().get(0), "id", ComparisonOperator.EQUALS, 1);
        assertTrue(((DeleteData) parse("/* a comment */ DELETE FROM t")).getPredicate().get(0).isEmpty());
    }

    @Test
    @DisplayName("CREATE TABLE and CREATE INDEX")
    void creates() {
        CreateTableData table = (CreateTableData) parse(
                "CREATE TABLE t (id INTEGER, age int, name VARCHAR(20), user INT, position INT)");
        assertEquals("t", table.getTableName());
        assertEquals(List.of("id", "age", "name", "user", "position"), table.getSchemaPresentation().getFieldNames());
        assertEquals(List.of("INTEGER", "INT", "VARCHAR(20)", "INT", "INT"),
                table.getSchemaPresentation().getFieldTypes().stream().map(String::toUpperCase).toList());

        CreateIndexData plain = (CreateIndexData) parse("CREATE INDEX idx_t_id ON t(id)");
        assertEquals("idx_t_id", plain.getIdxname());
        assertEquals("t", plain.getTblname());
        assertEquals("id", plain.getFieldname());
        assertEquals(false, plain.isUnique());

        CreateIndexData unique = (CreateIndexData) parse("create  unique\n index `u` on `t` (`item_desc`);");
        assertEquals("u", unique.getIdxname());
        assertEquals("t", unique.getTblname());
        assertEquals("item_desc", unique.getFieldname());
        assertTrue(unique.isUnique());
    }

    @Test
    @DisplayName("a backticked column in CREATE TABLE is that column")
    void backtickedColumn() {
        CreateTableData table = (CreateTableData) parse("CREATE TABLE c (id INT, `quoted` INT)");
        assertEquals(List.of("id", "quoted"), table.getSchemaPresentation().getFieldNames());
        assertThrows(RuntimeException.class, () -> parse("CREATE TABLE c (`two words` INT)"));
    }

    @Test
    @DisplayName("a SELECT asked for as an update is a QueryData, and a DELETE is not handed out as a query")
    void wrongEntryPoint() {
        assertTrue(parse("SELECT * FROM t") instanceof QueryData);
        assertNull(new ParserImpl("DELETE FROM t").queryCmd());
    }

    private static final List<String> REJECTED = List.of(
            // syntax errors (B01)
            "DELETE FROM t WHER id = 1", "DELETE FROM t WHERE id == 1", "DELETE FROM t WHERE",
            "UPDATE t SET name = 'x' WHER id = 1", "CREATE TABLE c (id INT", "SELECT * FROM t WHERE name = 'abc",
            "DELETE FROM t WHERE id = 1 /* open", "SELECT * FROM", "UPDATE t SET name := 'x'", "", "   ", ";",
            // more than one statement
            "DELETE FROM t; DELETE FROM u", "DELETE FROM t WHERE id = 1; garbage", "SELECT * FROM t;;",
            "SELECT 'x'; DELETE FROM t",
            // version comments are code to MySQL
            "DELETE FROM t WHERE id = 1 /*! AND id = 2 */", "DELETE FROM t /*!90000 WHERE id = 2 */",
            "SELECT * FROM t; /*! DELETE FROM t */",
            // WHERE (B02)
            "DELETE FROM t WHERE id IN (1, 2)", "DELETE FROM t WHERE id BETWEEN 1 AND 2",
            "DELETE FROM t WHERE name LIKE 'n1'", "DELETE FROM t WHERE name IS NULL",
            "DELETE FROM t WHERE id > 1 AND id < 5", "DELETE FROM t WHERE id >= 9", "DELETE FROM t WHERE id <= 9",
            "DELETE FROM t WHERE id <> 1", "DELETE FROM t WHERE id != 1", "DELETE FROM t WHERE id <=> 1",
            "DELETE FROM t WHERE id = 1 AND name = 'n1'", "DELETE FROM t WHERE (id = 1)",
            "DELETE FROM t WHERE id = 1 OR id = 2", "DELETE FROM t WHERE NOT id = 1", "DELETE FROM t WHERE 1 = id",
            "DELETE FROM t WHERE 1 = 1", "DELETE FROM t WHERE id = id", "DELETE FROM t WHERE t.id = 1",
            "DELETE FROM t WHERE id = 1 + 1", "DELETE FROM t WHERE id", "DELETE FROM t WHERE true",
            // literals
            "DELETE FROM t WHERE id = NULL", "DELETE FROM t WHERE id = true", "DELETE FROM t WHERE id = 0x1F",
            "DELETE FROM t WHERE id = - -1", "DELETE FROM t WHERE name = \"n1\"", "DELETE FROM t WHERE name = N'n1'",
            "DELETE FROM t WHERE name = _utf8'n1'", "DELETE FROM t WHERE name = 'a' 'b'",
            // numbers outside INT, or not integers (B25)
            "DELETE FROM t WHERE id > 3000000000", "DELETE FROM t WHERE id = 2147483648",
            "DELETE FROM t WHERE id = -2147483649", "DELETE FROM t WHERE id < 2.5", "DELETE FROM t WHERE id < 1e5",
            "INSERT INTO t (id, name) VALUES (3000000000, 'a')", "UPDATE t SET id = 1.5",
            "CREATE TABLE c (name VARCHAR(99999999999))",
            // other tables (B23, B30)
            "DELETE FROM t WHERE id IN (SELECT id FROM u)", "UPDATE t SET name = 'x' WHERE id IN (SELECT id FROM u)",
            "DELETE t FROM t JOIN u ON t.id = u.id", "SELECT * FROM t JOIN u ON t.id = u.id", "SELECT * FROM t, u",
            "DELETE FROM t WHERE id = (SELECT id FROM u)", "DELETE FROM t USING t", "DELETE t FROM t",
            "UPDATE t, u SET t.name = 'x'", "UPDATE t JOIN u ON t.id = u.id SET name = 'x'",
            "DELETE FROM archive.t WHERE id = 1", "SELECT * FROM archive.t", "UPDATE archive.t SET id = 1",
            "INSERT INTO archive.t (id) VALUES (1)", "CREATE TABLE archive.c (id INT)",
            "CREATE INDEX i ON archive.t (id)", "SELECT t.id FROM t", "SELECT t.* FROM t", "SELECT * FROM DUAL",
            // statements that wrap a write, and statements that do not exist here (B24)
            "EXPLAIN DELETE FROM t", "EXPLAIN UPDATE t SET name = 'x'", "DESCRIBE DELETE FROM t",
            "CREATE TRIGGER g BEFORE INSERT ON t FOR EACH ROW DELETE FROM u",
            "CREATE PROCEDURE p() DELETE FROM t", "CREATE EVENT e ON SCHEDULE EVERY 1 DAY DO DELETE FROM t",
            "DROP TABLE t", "TRUNCATE TABLE t", "REPLACE INTO t (id) VALUES (1)", "BEGIN", "SHOW TABLES",
            "CREATE VIEW v AS SELECT * FROM t", "ALTER TABLE t ADD COLUMN x INT",
            "WITH x AS (SELECT 1) DELETE FROM t", "WITH x AS (SELECT * FROM u) SELECT * FROM t",
            // unsupported clauses (B13, B26)
            "SELECT * FROM t ORDER BY id", "SELECT * FROM t LIMIT 1", "SELECT DISTINCT name FROM t",
            "SELECT ALL name FROM t", "SELECT HIGH_PRIORITY * FROM t", "SELECT * FROM t GROUP BY name",
            "SELECT * FROM t HAVING id = 1", "SELECT * FROM t WINDOW w AS (PARTITION BY id)",
            "SELECT * FROM t UNION SELECT * FROM u", "SELECT * FROM t FOR UPDATE", "SELECT * FROM t INTO OUTFILE 'x'",
            "SELECT * INTO @x FROM t", "(SELECT * FROM t)", "TABLE t", "VALUES ROW(1)", "SELECT 1",
            "SELECT *, id FROM t", "SELECT id AS x FROM t", "SELECT id x FROM t", "SELECT COUNT(*) FROM t",
            "SELECT id + 1 FROM t", "SELECT 'a' FROM t", "SELECT * FROM t AS x", "SELECT * FROM t x",
            "SELECT * FROM t PARTITION (p0)", "SELECT * FROM t USE INDEX (i)",
            "DELETE FROM t LIMIT 1", "DELETE FROM t ORDER BY id", "DELETE IGNORE FROM t", "DELETE LOW_PRIORITY FROM t",
            "DELETE QUICK FROM t", "DELETE FROM t PARTITION (p0)", "DELETE FROM t AS x WHERE id = 1",
            "UPDATE t SET name = 'x' LIMIT 1", "UPDATE t SET name = 'x' ORDER BY id", "UPDATE IGNORE t SET id = 1",
            "UPDATE LOW_PRIORITY t SET id = 1", "UPDATE t AS x SET id = 1", "UPDATE t SET t.name = 'x'",
            "UPDATE t SET name = DEFAULT", "UPDATE t SET name = other", "UPDATE t SET id = id + 1",
            // INSERT forms (B29)
            "INSERT INTO t SET id = 9, name = 'set'",
            "INSERT INTO t (id) VALUES (1) ON DUPLICATE KEY UPDATE id = 2", "INSERT INTO t VALUES (1, 'a')",
            "INSERT INTO t () VALUES ()", "INSERT INTO t (id) VALUES (1), (2)", "INSERT INTO t (id, name) VALUES (1)",
            "INSERT INTO t (id) VALUES (1, 'a')", "INSERT INTO t (id) SELECT id FROM u", "INSERT t (id) VALUES (1)",
            "INSERT INTO t (id) VALUE (1)", "INSERT IGNORE INTO t (id) VALUES (1)",
            "INSERT LOW_PRIORITY INTO t (id) VALUES (1)", "INSERT INTO t (t.id) VALUES (1)",
            "INSERT INTO t (id) VALUES (1) AS x", "INSERT INTO t (id) VALUES ROW(1)",
            "INSERT INTO t (id) VALUES (DEFAULT)", "INSERT INTO t PARTITION (p0) (id) VALUES (1)",
            // CREATE TABLE (B28)
            "CREATE TABLE IF NOT EXISTS c (id INT)", "CREATE TEMPORARY TABLE c (id INT)", "CREATE TABLE c LIKE t",
            "CREATE TABLE c AS SELECT * FROM t", "CREATE TABLE c (id INT) AS SELECT * FROM t",
            "CREATE TABLE c (id INT) ENGINE=InnoDB", "CREATE TABLE c (id INT) PARTITION BY HASH (id)",
            "CREATE TABLE c (id INT, pid INT, FOREIGN KEY (pid) REFERENCES t(id))",
            "CREATE TABLE c (id INT, PRIMARY KEY (id))", "CREATE TABLE c (id INT, UNIQUE (id))",
            "CREATE TABLE c (id INT PRIMARY KEY)", "CREATE TABLE c (id INT NOT NULL)",
            "CREATE TABLE c (id INT DEFAULT 1)", "CREATE TABLE c (id INT UNSIGNED)", "CREATE TABLE c (id INT(11))",
            "CREATE TABLE c (age SMALLINT)", "CREATE TABLE c (nm NVARCHAR(10))", "CREATE TABLE c (loc POINT)",
            "CREATE TABLE c (nm VARCHAR)", "CREATE TABLE c (nm VARCHAR(10) CHARACTER SET utf8)",
            "CREATE TABLE c (id INT, bad$name INT)", "CREATE TABLE c ()",
            // CREATE INDEX (B14 comes for free)
            "CREATE INDEX i ON t (id, name)", "CREATE INDEX i ON t (id DESC)", "CREATE INDEX i ON t (name(3))",
            "CREATE INDEX i ON t ((id + 1))", "CREATE INDEX i USING BTREE ON t (id)",
            "CREATE INDEX i ON t (id) USING BTREE", "CREATE INDEX i ON t (id) ALGORITHM = INPLACE",
            "CREATE FULLTEXT INDEX i ON t (name)", "CREATE SPATIAL INDEX i ON t (name)");

    @Test
    @DisplayName("every unsupported or malformed statement throws")
    void rejected() {
        List<String> accepted = new ArrayList<>();
        for (String sql : REJECTED) {
            try {
                parse(sql);
                accepted.add(sql);
            } catch (RuntimeException expected) {
                if (expected.getMessage() == null || expected.getMessage().isBlank()) {
                    accepted.add("(no message) " + sql);
                }
            }
        }
        assertEquals(List.of(), accepted, "statements that were not refused");
    }

    @Test
    @DisplayName("the message names what is unsupported, with the text as typed")
    void messages() {
        assertMessage("SELECT * FROM t ORDER BY id", "ORDER BY id");
        assertMessage("DELETE FROM t WHERE id BETWEEN 1 AND 2", "id BETWEEN 1 AND 2");
        assertMessage("EXPLAIN DELETE FROM t", "EXPLAIN");
        assertMessage("DROP TABLE t", "DROP");
        assertMessage("DELETE FROM t WHERE id = 3000000000", "3000000000");
    }

    private static void assertMessage(String sql, String part) {
        String message = assertThrows(RuntimeException.class, () -> parse(sql), sql).getMessage();
        assertTrue(message.contains(part), sql + " -> " + message);
    }

    @Test
    @DisplayName("deep nesting is an error, not a StackOverflowError (B36)")
    void deepNesting() {
        String parens = "SELECT * FROM t WHERE " + "(".repeat(4000) + "id = 1" + ")".repeat(4000);
        assertThrows(RuntimeException.class, () -> parse(parens));
        String negations = "SELECT * FROM t WHERE id = " + "- ".repeat(20000) + "1";
        assertThrows(RuntimeException.class, () -> parse(negations));
        // No parentheses or banned token here, so this one reaches the parser and overflows its stack.
        String blocks = "CREATE PROCEDURE p() " + "BEGIN ".repeat(3000) + "END ".repeat(3000);
        assertThrows(IllegalArgumentException.class, () -> parse(blocks));
        assertDoesNotThrow(() -> parse("SELECT * FROM t WHERE id = 1"), "the parser still works afterwards");
    }
}
