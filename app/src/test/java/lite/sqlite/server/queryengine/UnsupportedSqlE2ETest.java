package lite.sqlite.server.queryengine;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.DynamicTest.dynamicTest;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.stream.Stream;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;
import org.junit.jupiter.api.io.TempDir;

/**
 * Spec 003 S1.1: unsupported or malformed SQL returns an error from every entry point and changes
 * nothing. "Nothing" means the rows of both tables, and every byte on disk after close, compared
 * with a database that was opened and closed without running the statement.
 */
@DisplayName("Unsupported SQL E2E")
class UnsupportedSqlE2ETest {

    private static final int ROWS = 12;

    @TempDir
    Path tempDir;

    private static final List<String> BAD = List.of(
            // B01
            "DELETE FROM t WHER id = 1", "DELETE FROM t WHERE id == 1", "DELETE FROM t WHERE",
            "UPDATE t SET name = 'x' WHER id = 1", "CREATE TABLE c (id INT",
            // B02 (name > 'n5' is supported; see supportedSqlIsReadFromTheTree)
            "DELETE FROM t WHERE id IN (1, 2)", "DELETE FROM t WHERE id BETWEEN 1 AND 2",
            "DELETE FROM t WHERE name LIKE 'n1'", "DELETE FROM t WHERE name IS NULL",
            "DELETE FROM t WHERE id > 1 AND id < 5", "DELETE FROM t WHERE id >= 9", "DELETE FROM t WHERE id <> 1",
            "DELETE FROM t WHERE id != 1", "DELETE FROM t WHERE id = 1 AND name = 'n1'",
            "DELETE FROM t WHERE (id = 1)", "DELETE FROM t WHERE id = 1 OR id = 2",
            "UPDATE t SET name = 'x' WHERE id IN (1, 2)", "SELECT * FROM t WHERE id IN (1, 2)",
            // B23
            "DELETE FROM t WHERE id IN (SELECT id FROM u)", "UPDATE t SET name = 'x' WHERE id IN (SELECT id FROM u)",
            "DELETE t FROM t JOIN u ON t.id = u.id", "SELECT * FROM t JOIN u ON t.id = u.id",
            // B24
            "EXPLAIN DELETE FROM t", "EXPLAIN UPDATE t SET name = 'x'", "DESCRIBE DELETE FROM t",
            "CREATE TRIGGER g BEFORE INSERT ON t FOR EACH ROW DELETE FROM u", "CREATE PROCEDURE p() DELETE FROM t",
            "CREATE EVENT e ON SCHEDULE EVERY 1 DAY DO DELETE FROM t",
            // B13
            "SELECT * FROM t ORDER BY id", "SELECT * FROM t LIMIT 1", "SELECT DISTINCT name FROM t",
            "SELECT * FROM t GROUP BY name", "SELECT * FROM t HAVING id = 1",
            "SELECT * FROM t UNION SELECT * FROM u", "DELETE FROM t LIMIT 1",
            // B25
            "DELETE FROM t WHERE id > 3000000000", "DELETE FROM t WHERE id < 2.5",
            // B26
            "UPDATE t SET name = 'x' LIMIT 1", "UPDATE t SET name = 'x' ORDER BY id",
            // B29
            "INSERT INTO t SET id = 99, name = 'set'",
            "INSERT INTO t (id, name) VALUES (99, 'a') ON DUPLICATE KEY UPDATE name = 'b'",
            // B30
            "DELETE FROM archive.t WHERE id = 1", "UPDATE archive.t SET name = 'x'", "SELECT * FROM archive.t",
            "INSERT INTO archive.t (id, name) VALUES (99, 'a')",
            // B36
            "DELETE FROM t WHERE " + "(".repeat(4000) + "id = 1" + ")".repeat(4000),
            // more than one statement, version comments, and other forms
            "DELETE FROM t; DELETE FROM u", "DELETE FROM t WHERE id = 1; garbage",
            "DELETE FROM t /*!90000 WHERE id = 2 */", "DELETE FROM t WHERE id = 1 /*! AND id = 2 */",
            "DELETE IGNORE FROM t", "DELETE FROM t AS x", "UPDATE IGNORE t SET name = 'x'",
            "INSERT IGNORE INTO t (id, name) VALUES (99, 'a')", "INSERT INTO t (id, name) VALUES (99, 'a'), (98, 'b')",
            "CREATE TABLE IF NOT EXISTS c (id INT)", "CREATE TEMPORARY TABLE c (id INT)",
            "CREATE TABLE c (id INT PRIMARY KEY)", "CREATE TABLE c (age SMALLINT)",
            "CREATE TABLE c (id INT, pid INT, FOREIGN KEY (pid) REFERENCES p(id))",
            "CREATE TABLE archive.c (id INT)", "CREATE INDEX i ON t (id, name)", "CREATE INDEX i ON archive.t (id)",
            "CREATE FULLTEXT INDEX i ON t (name)", "DROP TABLE t", "TRUNCATE TABLE t",
            "REPLACE INTO t (id, name) VALUES (1, 'z')");

    @TestFactory
    @DisplayName("a bad statement errors on every entry point and changes nothing")
    Stream<DynamicTest> badStatementsChangeNothing() {
        Path template = createDatabase(tempDir.resolve("template"));
        Map<String, String> control = bytes(template);
        new QueryEngineImpl(template.toFile()).close();
        assertEquals(control, bytes(template), "precondition: open and close alone changes no byte");

        List<DynamicTest> tests = new ArrayList<>();
        for (int i = 0; i < BAD.size(); i++) {
            String sql = BAD.get(i);
            Path dir = tempDir.resolve("case" + i);
            tests.add(dynamicTest(i + " " + (sql.length() > 90 ? sql.substring(0, 90) + "..." : sql), () -> {
                copy(template, dir);
                QueryEngineImpl engine = new QueryEngineImpl(dir.toFile());
                try {
                    List<List<String>> t = rows(engine, "t");
                    List<List<String>> u = rows(engine, "u");
                    assertAll(
                            () -> assertNotNull(engine.doQuery(sql).getErrorMessage(), "doQuery"),
                            () -> assertNotNull(engine.doCreateIndex(sql).getErrorMessage(), "doCreateIndex"),
                            () -> assertNotNull(engine.doUpdate(sql).getErrorMessage(), "doUpdate"),
                            () -> assertEquals(t, rows(engine, "t"), "rows of t"),
                            () -> assertEquals(u, rows(engine, "u"), "rows of u"));
                } finally {
                    engine.close();
                }
                assertEquals(control, bytes(dir), "files after close");
            }));
        }
        return tests.stream();
    }

    @Test
    @DisplayName("the supported shapes still run, and strings compare without their quotes")
    void supportedSqlIsReadFromTheTree() {
        Path dir = createDatabase(tempDir.resolve("supported"));
        QueryEngineImpl engine = new QueryEngineImpl(dir.toFile());
        try {
            // ids 6 to 9 are the names above 'n5' as text (B02)
            ok(engine, "DELETE FROM t WHERE name > 'n5';");
            assertEquals(List.of("1", "2", "3", "4", "5", "10", "11", "12"),
                    rows(engine, "t").stream().map(row -> row.get(0)).toList());
            ok(engine, "UPDATE t SET name = 'it''s; a LIMIT' WHERE id < 2 -- only id 1");
            ok(engine, "INSERT INTO t (id, name) VALUES (-7, 'where');");
            assertEquals(List.of(List.of("1", "it's; a LIMIT")),
                    engine.doQuery("SELECT * FROM t WHERE id = 1;").getRows());
            assertEquals(List.of(List.of("where")),
                    engine.doQuery("SELECT name FROM t WHERE id = -7").getRows());
            assertEquals(ROWS, rows(engine, "u").size(), "u is untouched");
        } finally {
            engine.close();
        }
    }

    private static Path createDatabase(Path dir) {
        QueryEngineImpl engine = new QueryEngineImpl(dir.toFile());
        try {
            for (String table : List.of("t", "u")) {
                ok(engine, "CREATE TABLE " + table + " (id INTEGER, name VARCHAR(20))");
                for (int i = 1; i <= ROWS; i++) {
                    ok(engine, "INSERT INTO " + table + " (id, name) VALUES (" + i + ", 'n" + i + "')");
                }
            }
            assertNull(engine.doCreateIndex("CREATE UNIQUE INDEX idx_id ON t (id)").getErrorMessage());
        } finally {
            engine.close();
        }
        new QueryEngineImpl(dir.toFile()).close();
        return dir;
    }

    private static void ok(QueryEngineImpl engine, String sql) {
        assertNull(engine.doUpdate(sql).getErrorMessage(), sql);
    }

    private static List<List<String>> rows(QueryEngineImpl engine, String table) {
        return engine.doQuery("SELECT * FROM " + table).getRows();
    }

    /** Every file of the database but the lock, by name, as hex. */
    private static Map<String, String> bytes(Path dir) {
        Map<String, String> files = new TreeMap<>();
        try (Stream<Path> list = Files.list(dir)) {
            for (Path file : list.toList()) {
                String name = file.getFileName().toString();
                if (!name.equals(QueryEngineImpl.LOCK_FILE_NAME)) {
                    files.put(name, HexFormat.of().formatHex(Files.readAllBytes(file)));
                }
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return files;
    }

    private static void copy(Path from, Path to) throws IOException {
        Files.createDirectories(to);
        try (Stream<Path> list = Files.list(from)) {
            for (Path file : list.toList()) {
                Files.copy(file, to.resolve(file.getFileName()));
            }
        }
    }
}
