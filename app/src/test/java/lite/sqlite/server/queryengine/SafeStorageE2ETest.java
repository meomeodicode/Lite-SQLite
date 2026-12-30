package lite.sqlite.server.queryengine;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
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

import lite.sqlite.cli.RowAddress;
import lite.sqlite.cli.TableDto;
import lite.sqlite.server.storage.index.TableIndex;
import lite.sqlite.server.storage.table.RecordId;
import lite.sqlite.server.storage.table.Table;

/** Spec 003 S3.1, S3.2, S3.3 and S3.5: which names and values are stored, and what a refusal leaves behind. */
@DisplayName("Safe names and values E2E")
class SafeStorageE2ETest {

    private static final String E_ACUTE = "\u00e9"; // 2 bytes in UTF-8
    private static final String EMOJI = "\ud83d\ude00"; // one character, 2 chars in Java, 4 bytes in UTF-8

    @TempDir
    Path tempDir;

    // --- S3.1 table names ---

    @TestFactory
    @DisplayName("a table name that is not a plain identifier is refused and no file appears anywhere")
    Stream<DynamicTest> badTableNames() {
        List<String> names = List.of("`../outside`", "`x/../../escaped`", "`a/b`", "`a\\b`", "`a b`", "`a.b`",
                "`a-b`", "`1abc`", "`caf" + E_ACUTE + "`", "a$b");
        return names.stream().map(name -> DynamicTest.dynamicTest(name, () -> {
            Path parent = tempDir.resolve("p" + names.indexOf(name));
            Path dir = parent.resolve("db");
            createAndClose(dir);
            Map<String, String> before = bytes(dir);

            QueryEngineImpl engine = new QueryEngineImpl(dir.toFile());
            String error;
            try {
                error = engine.doUpdate("CREATE TABLE " + name + " (id INT)").getErrorMessage();
            } finally {
                engine.close();
            }
            assertNotNull(error, "error");
            assertTrue(error.contains("table name"), error);
            try (Stream<Path> outside = Files.list(parent)) {
                assertEquals(List.of(dir), outside.toList(), "nothing next to the database directory");
            }
            assertEquals(before, bytes(dir), "files of the database");
        }));
    }

    @Test
    @DisplayName("a plain identifier, also in backticks, is accepted")
    void goodTableNames() {
        Path dir = tempDir.resolve("good");
        createAndClose(dir, "CREATE TABLE _x (id INT)", "CREATE TABLE A9_ (id INT)", "CREATE TABLE `Ok_1` (id INT)");
    }

    @TestFactory
    @DisplayName("a name that differs from a table's only by case is refused before any file is touched")
    Stream<DynamicTest> namesThatDifferByCase() {
        return Stream.of(0, 3).map(rows -> DynamicTest.dynamicTest(rows + " rows", () -> {
            Path dir = tempDir.resolve("case" + rows);
            List<String> setUp = new ArrayList<>(List.of("CREATE TABLE Users (id INT)"));
            for (int i = 0; i < rows; i++) {
                setUp.add("INSERT INTO Users (id) VALUES (" + i + ")");
            }
            createAndClose(dir, setUp.toArray(String[]::new));
            Map<String, String> before = bytes(dir);

            // Twice: the refusal must also hold for a database that was just opened.
            for (int open = 0; open < 2; open++) {
                QueryEngineImpl engine = new QueryEngineImpl(dir.toFile());
                try {
                    for (String name : List.of("users", "USERS", "`uSers`", "Users")) {
                        String error = engine.doUpdate("CREATE TABLE " + name + " (id INT)").getErrorMessage();
                        assertNotNull(error, name);
                        assertTrue(error.contains("'Users' already exists"), name + " -> " + error);
                    }
                    assertEquals(rows, rows(engine, "SELECT * FROM Users").size());
                    assertNotNull(engine.doQuery("SELECT * FROM users").getErrorMessage(),
                            "other statements look the name up exactly");
                } finally {
                    engine.close();
                }
                assertEquals(before, bytes(dir), "open " + open);
            }
        }));
    }

    // --- S3.2 every column ---

    @TestFactory
    @DisplayName("an INSERT that leaves out a column names it and changes no byte")
    Stream<DynamicTest> missingColumns() {
        record Case(String columns, String values, String missing) {
        }
        List<Case> cases = List.of(
                new Case("id", "2", "name, age"),
                new Case("NAME, age", "'b', 2", "id"),
                new Case("age, id", "2, 2", "name"),
                new Case("name", "'b'", "id, age"));
        return cases.stream().map(c -> DynamicTest.dynamicTest("(" + c.columns() + ")", () -> {
            Path dir = tempDir.resolve("missing" + cases.indexOf(c));
            createAndClose(dir, "CREATE TABLE t (id INT, name VARCHAR(5), age INT)",
                    "CREATE UNIQUE INDEX by_id ON t (id)", "INSERT INTO t (id, name, age) VALUES (1, 'a', 1)");

            String error = refused(dir, "INSERT INTO t (" + c.columns() + ") VALUES (" + c.values() + ")");
            assertTrue(error.contains("missing: " + c.missing()), error);
        }));
    }

    // --- S3.3 string length ---

    private static final String STRINGS = "CREATE TABLE t (id INT, wide VARCHAR(255), three VARCHAR(3), one VARCHAR(1))";

    @Test
    @DisplayName("a string up to n characters and 255 bytes is stored and comes back unchanged")
    void stringsThatFit() {
        List<List<String>> values = List.of(
                List.of("a".repeat(255), "abc", "a"),
                List.of(E_ACUTE.repeat(127), E_ACUTE.repeat(3), E_ACUTE),
                List.of(EMOJI.repeat(63), EMOJI.repeat(3), EMOJI),
                List.of("\u20ac".repeat(85), "", "")); // 255 bytes exactly
        Path dir = tempDir.resolve("fit");
        List<List<String>> expected = new ArrayList<>();
        QueryEngineImpl engine = new QueryEngineImpl(dir.toFile());
        try {
            ok(engine, STRINGS);
            for (int i = 0; i < values.size(); i++) {
                List<String> v = values.get(i);
                ok(engine, "INSERT INTO t (id, wide, three, one) VALUES (" + i + ", '" + v.get(0) + "', '"
                        + v.get(1) + "', '" + v.get(2) + "')");
                ok(engine, "UPDATE t SET wide = '" + v.get(0) + "', three = '" + v.get(1) + "', one = '"
                        + v.get(2) + "' WHERE id = " + i);
                expected.add(List.of(String.valueOf(i), v.get(0), v.get(1), v.get(2)));
            }
        } finally {
            engine.close();
        }
        QueryEngineImpl reopened = new QueryEngineImpl(dir.toFile());
        try {
            assertEquals(expected, rows(reopened, "SELECT * FROM t"));
        } finally {
            reopened.close();
        }
    }

    @TestFactory
    @DisplayName("a longer string is an error that names the column and the limit, and changes no byte")
    Stream<DynamicTest> stringsThatDoNotFit() {
        record Case(String column, String value, String limit) {
        }
        List<Case> cases = List.of(
                new Case("wide", "a".repeat(256), "255 characters"),
                new Case("wide", E_ACUTE.repeat(128), "255 bytes"),
                new Case("wide", E_ACUTE.repeat(130), "255 bytes"),
                new Case("wide", EMOJI.repeat(64), "255 bytes"),
                new Case("wide", "\u20ac".repeat(86), "255 bytes"),
                new Case("three", "abcd", "3 characters"),
                new Case("three", EMOJI.repeat(4), "3 characters"),
                new Case("one", "ab", "1 characters"),
                new Case("one", EMOJI.repeat(2), "1 characters"));
        List<DynamicTest> tests = new ArrayList<>();
        for (int i = 0; i < cases.size(); i++) {
            Case c = cases.get(i);
            Path dir = tempDir.resolve("long" + i);
            String values = Stream.of("wide", "three", "one")
                    .map(column -> column.equals(c.column()) ? "'" + c.value() + "'" : "'x'")
                    .reduce((a, b) -> a + ", " + b).orElseThrow();
            // The last one matches no row: the value is wrong whether or not there is a row to take it.
            List<String> statements = List.of(
                    "INSERT INTO t (id, wide, three, one) VALUES (2, " + values + ")",
                    "UPDATE t SET " + c.column() + " = '" + c.value() + "' WHERE id = 1",
                    "UPDATE t SET id = 9, " + c.column() + " = '" + c.value() + "'",
                    "UPDATE t SET " + c.column() + " = '" + c.value() + "' WHERE id = 77");
            tests.add(DynamicTest.dynamicTest(i + " " + c.column() + ", " + c.limit(), () -> {
                createAndClose(dir, STRINGS, "INSERT INTO t (id, wide, three, one) VALUES (1, 'a', 'b', 'c')");
                for (String sql : statements) {
                    String error = refused(dir, sql);
                    assertTrue(error.contains("'" + c.column() + "'") && error.contains(c.limit()), error);
                }
            }));
        }
        return tests.stream();
    }

    @Test
    @DisplayName("half of a surrogate pair is an error: the page would store it as '?', a different key")
    void brokenUnicode() {
        Path dir = tempDir.resolve("surrogate");
        createAndClose(dir, "CREATE TABLE t (v VARCHAR(5))", "CREATE UNIQUE INDEX by_v ON t (v)",
                "INSERT INTO t (v) VALUES ('?')");
        for (String half : List.of("\ud800", "a\ude00")) {
            assertTrue(refused(dir, "INSERT INTO t (v) VALUES ('" + half + "')").contains("'v'"));
            assertTrue(refused(dir, "UPDATE t SET v = '" + half + "'").contains("'v'"));
        }
    }

    @Test
    @DisplayName("WHERE may compare a column with a string longer than the column")
    void longLiteralInWhere() {
        QueryEngineImpl engine = new QueryEngineImpl(tempDir.resolve("where").toFile());
        try {
            ok(engine, STRINGS);
            ok(engine, "INSERT INTO t (id, wide, three, one) VALUES (1, 'a', 'b', 'c')");
            String longer = "b".repeat(300);
            assertEquals(List.of(), rows(engine, "SELECT id FROM t WHERE three = '" + longer + "'"));
            assertEquals(List.of(List.of("1")), rows(engine, "SELECT id FROM t WHERE three < '" + longer + "'"));
            ok(engine, "UPDATE t SET one = 'd' WHERE three < '" + longer + "'");
            ok(engine, "DELETE FROM t WHERE three = '" + longer + "'");
            assertEquals(1, rows(engine, "SELECT id FROM t").size());
        } finally {
            engine.close();
        }
    }

    @Test
    @DisplayName("CREATE TABLE takes VARCHAR(n) only with n from 1 to 255")
    void varcharLengthAtCreate() {
        Path dir = tempDir.resolve("length");
        createAndClose(dir, "CREATE TABLE a (v VARCHAR(1))", "CREATE TABLE b (v VARCHAR(255))");
        for (String n : List.of("0", "256", "500", "2147483647")) {
            String error = refused(dir, "CREATE TABLE c (id INT, v VARCHAR(" + n + "))");
            assertTrue(error.contains("VARCHAR") && error.contains("255"), n + " -> " + error);
        }
    }

    // --- S3.5 an index update that fails ---

    @TestFactory
    @DisplayName("an index update that fails aborts the INSERT: no row in the table, the indexes or after a reopen")
    Stream<DynamicTest> failingIndexUpdate() {
        return Stream.of(false, true).map(unique -> DynamicTest.dynamicTest("unique = " + unique, () -> {
            Path dir = tempDir.resolve("broken" + unique);
            QueryEngineImpl engine = new QueryEngineImpl(dir.toFile());
            try {
                ok(engine, "CREATE TABLE t (id INT, name VARCHAR(20))");
                index(engine, "CREATE UNIQUE INDEX by_id ON t (id)");
                index(engine, "CREATE INDEX by_name ON t (name)");
                ok(engine, "INSERT INTO t (id, name) VALUES (1, 'a')");
                // Added after the two real ones, so they already hold the key when it throws.
                engine.tableForTest("t").addIndex(new TableIndex<Integer>("broken", "t", "id", unique, 100) {
                    @Override
                    public void insert(Integer key, RecordId recordToInsert) {
                        throw new IllegalStateException("index is broken");
                    }
                });

                String error = engine.doUpdate("INSERT INTO t (id, name) VALUES (2, 'b')").getErrorMessage();
                assertNotNull(error, "the statement must fail");
                assertTrue(error.contains("index is broken"), error);
                assertEquals(List.of(List.of("1", "a")), rows(engine, "SELECT * FROM t"));
                assertNull(search(engine, "by_id", 2), "key left in the unique index");
                assertEquals(List.of(), searchAll(engine, "by_name", "b"), "key left in the plain index");
            } finally {
                engine.close();
            }
            QueryEngineImpl reopened = new QueryEngineImpl(dir.toFile());
            try {
                assertEquals(List.of(List.of("1", "a")), rows(reopened, "SELECT * FROM t"));
                assertNull(search(reopened, "by_id", 2));
                ok(reopened, "INSERT INTO t (id, name) VALUES (2, 'b')");
                assertEquals(List.of(List.of("2", "b")), rows(reopened, "SELECT * FROM t WHERE id = 2"));
            } finally {
                reopened.close();
            }
        }));
    }

    // --- the slot an INSERT puts in the index ---

    // Only INSERT computes a row's slot for the index; UPDATE, DELETE and open read it from the page.
    // So each check comes right after an INSERT.

    @Test
    @DisplayName("an INSERT that compacts a page with dead slots indexes the slot the row really got")
    void slotAfterCompaction() throws IOException {
        QueryEngineImpl engine = new QueryEngineImpl(tempDir.resolve("compact").toFile());
        try {
            ok(engine, "CREATE TABLE t (id INT, a VARCHAR(255))");
            index(engine, "CREATE UNIQUE INDEX by_id ON t (id)");
            String text = "x".repeat(255);
            for (int i = 0; i < 15; i++) { // 268 bytes each with its slot: the page is full
                ok(engine, "INSERT INTO t (id, a) VALUES (" + i + ", '" + text + "')");
                assertIndexedWhereStored(engine, i);
            }
            for (int i : List.of(2, 5, 8, 11)) { // over 20% dead makes INSERT compact, under 30% keeps DELETE from it
                ok(engine, "DELETE FROM t WHERE id = " + i);
            }
            ok(engine, "INSERT INTO t (id, a) VALUES (100, '" + text + "')");

            assertIndexedWhereStored(engine, 100);
            assertEquals(new RowAddress(0, 15), address(engine, 100), "same page, after the dead slots");
        } finally {
            engine.close();
        }
    }

    @Test
    @DisplayName("an INSERT that compacts a page with no live row indexes slot 0")
    void slotAfterThePageEmptied() throws IOException {
        QueryEngineImpl engine = new QueryEngineImpl(tempDir.resolve("empty").toFile());
        try {
            List<String> columns = Stream.iterate(0, i -> i + 1).limit(7).map(i -> "c" + i).toList();
            ok(engine, "CREATE TABLE t (id INT, " + String.join(" VARCHAR(255), ", columns) + " VARCHAR(255))");
            index(engine, "CREATE UNIQUE INDEX by_id ON t (id)");
            String insert = "INSERT INTO t (id, " + String.join(", ", columns) + ") VALUES (%d, "
                    + String.join(", ", Collections.nCopies(7, "'" + "x".repeat(255) + "'")) + ")";
            ok(engine, insert.formatted(1));
            ok(engine, insert.formatted(2));
            ok(engine, "DELETE FROM t"); // two slots are too few for DELETE to compact
            ok(engine, insert.formatted(3));

            assertIndexedWhereStored(engine, 3);
            assertEquals(new RowAddress(0, 0), address(engine, 3));
        } finally {
            engine.close();
        }
    }

    private static RowAddress address(QueryEngineImpl engine, int id) {
        TableDto all = engine.doQuery("SELECT id FROM t"); // a scan: it does not use the index
        int row = all.getRows().indexOf(List.of(String.valueOf(id)));
        assertTrue(row >= 0, "row " + id + " in the table");
        return all.getRowAddresses().get(row);
    }

    private static void assertIndexedWhereStored(QueryEngineImpl engine, int id) throws IOException {
        Table table = engine.tableForTest("t");
        RecordId rid = search(engine, "by_id", id);
        assertNotNull(rid, "index entry of " + id);
        assertEquals(address(engine, id), new RowAddress(rid.getBlockId().getBlockNum(), rid.getSlotNumber()));
        assertEquals(id, table.getRecord(rid).getValues()[0]);
    }

    // --- helpers ---

    @SuppressWarnings("unchecked")
    private static <K extends Comparable<K>> TableIndex<K> indexNamed(QueryEngineImpl engine, String name) {
        return (TableIndex<K>) engine.tableForTest("t").getIndexes().stream()
                .filter(index -> index.getIndexName().equals(name)).findFirst().orElseThrow();
    }

    private static RecordId search(QueryEngineImpl engine, String index, int key) {
        return SafeStorageE2ETest.<Integer>indexNamed(engine, index).search(key);
    }

    private static List<RecordId> searchAll(QueryEngineImpl engine, String index, String key) {
        return SafeStorageE2ETest.<String>indexNamed(engine, index).searchAll(key);
    }

    /** Runs one statement that must fail, and checks that open, statement and close change no byte. */
    private static String refused(Path dir, String sql) {
        Map<String, String> before = bytes(dir);
        QueryEngineImpl engine = new QueryEngineImpl(dir.toFile());
        String error;
        try {
            error = engine.doUpdate(sql).getErrorMessage();
        } finally {
            engine.close();
        }
        assertNotNull(error, sql);
        assertAll(sql, () -> assertEquals(before, bytes(dir), error));
        return error;
    }

    private static void createAndClose(Path dir, String... statements) {
        QueryEngineImpl engine = new QueryEngineImpl(dir.toFile());
        try {
            for (String sql : statements) {
                if (sql.contains("INDEX")) {
                    index(engine, sql);
                } else {
                    ok(engine, sql);
                }
            }
        } finally {
            engine.close();
        }
        // A second open and close: what a later one writes is then already written.
        new QueryEngineImpl(dir.toFile()).close();
    }

    private static void ok(QueryEngineImpl engine, String sql) {
        assertNull(engine.doUpdate(sql).getErrorMessage(), sql);
    }

    private static void index(QueryEngineImpl engine, String sql) {
        assertNull(engine.doCreateIndex(sql).getErrorMessage(), sql);
    }

    private static List<List<String>> rows(QueryEngineImpl engine, String sql) {
        TableDto result = engine.doQuery(sql);
        assertNull(result.getErrorMessage(), sql);
        return result.getRows();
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
}
