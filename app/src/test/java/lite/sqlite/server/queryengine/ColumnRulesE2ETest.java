package lite.sqlite.server.queryengine;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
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

import lite.sqlite.cli.TableDto;
import lite.sqlite.server.catalog.Catalog;
import lite.sqlite.server.catalog.Catalog.ColumnDef;
import lite.sqlite.server.catalog.Catalog.IndexDef;
import lite.sqlite.server.catalog.Catalog.TableDef;
import lite.sqlite.server.catalog.CatalogStore;

/**
 * Spec 003 S2.2 to S2.5: how every clause reads a column name, and the statements that must fail
 * without changing a byte.
 */
@DisplayName("Column names and types E2E")
class ColumnRulesE2ETest {

    @TempDir
    Path tempDir;

    // --- names ---

    @TestFactory
    @DisplayName("every clause finds a column in any case and in backticks, and uses the schema's spelling")
    Stream<DynamicTest> anySpelling() {
        // How to write the columns Id, userName and item_desc.
        List<List<String>> spellings = List.of(
                List.of("Id", "userName", "item_desc"),
                List.of("ID", "USERNAME", "ITEM_DESC"),
                List.of("`Id`", "`userName`", "`item_desc`"),
                List.of("`id`", "`username`", "`Item_Desc`"));
        return spellings.stream().map(spelling -> DynamicTest.dynamicTest(spelling.toString(),
                () -> everyClause(tempDir.resolve("s" + spellings.indexOf(spelling)),
                        spelling.get(0), spelling.get(1), spelling.get(2),
                        spelling.get(0).startsWith("`") ? "`t`" : "t")));
    }

    private void everyClause(Path dir, String id, String name, String desc, String t) {
        QueryEngineImpl engine = new QueryEngineImpl(dir.toFile());
        try {
            ok(engine, "CREATE TABLE " + t + " (Id INT, userName VARCHAR(20), item_desc VARCHAR(20))");
            ok(engine, "INSERT INTO " + t + " (" + id + ", " + name + ", " + desc + ") VALUES (1, 'ann', 'pen')");
            index(engine, "CREATE UNIQUE INDEX `by_id` ON " + t + " (" + id + ")");
            index(engine, "CREATE INDEX by_desc ON " + t + " (" + desc + ")");
            ok(engine, "INSERT INTO " + t + " (" + id + ", " + name + ", " + desc + ") VALUES (2, 'bob', 'ink')");
            ok(engine, "INSERT INTO " + t + " (" + id + ", " + name + ", " + desc + ") VALUES (3, 'cy', 'ink')");

            TableDto selected = engine.doQuery("SELECT " + name + ", " + id + " FROM " + t);
            assertEquals(List.of("userName", "Id"), selected.getColumnNames(), "header");
            assertEquals(List.of(List.of("ann", "1"), List.of("bob", "2"), List.of("cy", "3")), selected.getRows());
            assertEquals(List.of("Id", "userName", "item_desc"),
                    engine.doQuery("SELECT * FROM " + t).getColumnNames());

            engine.startTracing();
            assertEquals(List.of(List.of("2", "bob", "ink")), rows(engine, t, id + " = 2"));
            assertEquals("by_id", engine.snapshot().access().index(), "unique index used");
            assertEquals(2, rows(engine, t, desc + " = 'ink'").size());
            assertEquals("by_desc", engine.snapshot().access().index(), "index used");
            assertEquals(List.of(List.of("2", "bob", "ink")), rows(engine, t, name + " = 'bob'"), "no index");
            assertEquals(2, rows(engine, t, id + " > 1").size());
            assertEquals(1, rows(engine, t, name + " < 'b'").size());

            ok(engine, "UPDATE " + t + " SET " + name + " = 'bo' WHERE " + id + " = 2");
            ok(engine, "UPDATE " + t + " SET " + desc + " = 'cap' WHERE " + name + " = 'cy'");
            ok(engine, "DELETE FROM " + t + " WHERE " + desc + " = 'pen'");
        } finally {
            engine.close();
        }
        QueryEngineImpl reopened = new QueryEngineImpl(dir.toFile());
        try {
            assertEquals(List.of(List.of("2", "bo", "ink"), List.of("3", "cy", "cap")),
                    reopened.doQuery("SELECT * FROM " + t).getRows());
            assertEquals(List.of("Id", "item_desc"), reopened.tableForTest("t").getIndexes().stream()
                    .map(index -> index.getColumnName()).toList(), "index definitions keep the schema's spelling");
        } finally {
            reopened.close();
        }
    }

    @Test
    @DisplayName("an index saved with another spelling of its column is used after the reopen")
    void indexDefinitionInAnotherCase() throws IOException {
        Path dir = tempDir.resolve("oldIndex");
        createAndClose(dir, "CREATE TABLE t (id INT, v INT)", "INSERT INTO t (id, v) VALUES (1, 10)");
        rewriteCatalog(dir, List.of("id", "v"), List.of(new IndexDef("i", "ID", true, 100)));

        QueryEngineImpl engine = new QueryEngineImpl(dir.toFile());
        try {
            engine.startTracing();
            assertEquals(List.of(List.of("1", "10")), rows(engine, "t", "id = 1"));
            assertEquals("i", engine.snapshot().access().index());
        } finally {
            engine.close();
        }
    }

    @Test
    @DisplayName("an existing table with columns that differ only by case opens, and exact names work")
    void columnsThatDifferOnlyByCase() throws IOException {
        Path dir = tempDir.resolve("twins");
        createAndClose(dir, "CREATE TABLE t (a INT, b INT)", "INSERT INTO t (a, b) VALUES (1, 2)");
        rewriteCatalog(dir, List.of("id", "ID"), List.of());

        QueryEngineImpl engine = new QueryEngineImpl(dir.toFile());
        try {
            ok(engine, "INSERT INTO t (ID, id) VALUES (4, 3)");
            index(engine, "CREATE UNIQUE INDEX upper_id ON t (ID)");
            ok(engine, "UPDATE t SET ID = 5 WHERE id = 3");
            ok(engine, "UPDATE t SET id = 6 WHERE ID = 2");
            for (String sql : List.of("SELECT Id FROM t", "SELECT * FROM t WHERE iD = 1",
                    "UPDATE t SET Id = 0", "DELETE FROM t WHERE Id = 6")) {
                TableDto result = sql.startsWith("SELECT") ? engine.doQuery(sql) : engine.doUpdate(sql);
                assertTrue(String.valueOf(result.getErrorMessage()).contains("does not exist"),
                        sql + " -> " + result.getErrorMessage());
            }
        } finally {
            engine.close();
        }
        QueryEngineImpl reopened = new QueryEngineImpl(dir.toFile());
        try {
            TableDto ids = reopened.doQuery("SELECT ID, id FROM t");
            assertEquals(List.of("ID", "id"), ids.getColumnNames());
            assertEquals(List.of(List.of("2", "6"), List.of("5", "3")), ids.getRows());
            reopened.startTracing();
            assertEquals(List.of(List.of("3", "5")), rows(reopened, "t", "ID = 5"));
            assertEquals("upper_id", reopened.snapshot().access().index());
            assertEquals(List.of(), rows(reopened, "t", "id = 5"));
        } finally {
            reopened.close();
        }
    }

    @Test
    @DisplayName("a backticked table name is the same table in every statement")
    void backtickedTableNames() {
        QueryEngineImpl engine = new QueryEngineImpl(tempDir.resolve("ticks").toFile());
        try {
            ok(engine, "CREATE TABLE `bt` (`id` INT)");
            ok(engine, "INSERT INTO `bt` (id) VALUES (1)");
            ok(engine, "INSERT INTO bt (id) VALUES (2)");
            ok(engine, "UPDATE `bt` SET id = 3 WHERE id = 2");
            ok(engine, "DELETE FROM `bt` WHERE id = 1");
            index(engine, "CREATE INDEX i ON `bt` (id)");
            assertEquals(List.of(List.of("3")), engine.doQuery("SELECT * FROM `bt`").getRows());
            assertEquals(List.of(List.of("3")), engine.doQuery("SELECT `id` FROM bt").getRows());
        } finally {
            engine.close();
        }
    }

    // --- statements that must fail ---

    private static final String UNKNOWN = "Column 'nosuch' does not exist in table ";

    @TestFactory
    @DisplayName("an unknown column is an error in every clause and nothing changes")
    Stream<DynamicTest> unknownColumn() {
        List<Failure> cases = new ArrayList<>();
        // e is empty: the name is wrong even when there is no row to look at.
        for (String table : List.of("t", "e")) {
            for (String sql : List.of(
                    "SELECT nosuch FROM " + table,
                    "SELECT id, nosuch FROM " + table,
                    "SELECT * FROM " + table + " WHERE nosuch = 1",
                    "SELECT * FROM " + table + " WHERE `nosuch` = 'a'",
                    "UPDATE " + table + " SET nosuch = 1",
                    "UPDATE " + table + " SET id = 77, nosuch = 1",
                    "UPDATE " + table + " SET id = 77 WHERE nosuch = 1",
                    "DELETE FROM " + table + " WHERE nosuch > 0",
                    "INSERT INTO " + table + " (id, nosuch) VALUES (50, 'a')",
                    "CREATE INDEX x ON " + table + " (nosuch)")) {
                cases.add(new Failure(sql, List.of(UNKNOWN + "'" + table + "'")));
            }
        }
        return failures(cases);
    }

    @TestFactory
    @DisplayName("a literal of the wrong type is an error in every clause and nothing changes")
    Stream<DynamicTest> wrongType() {
        List<Failure> cases = new ArrayList<>();
        List<String> number = List.of("'id'", "INTEGER");
        List<String> text = List.of("'name'", "VARCHAR");
        for (String table : List.of("t", "e")) {
            // id has an index, age has none.
            for (String where : List.of("id = '5'", "id > '5'", "id < '5'", "id = ''", "age = '5'")) {
                List<String> expected = where.startsWith("age") ? List.of("'age'", "INTEGER") : number;
                cases.add(new Failure("SELECT * FROM " + table + " WHERE " + where, expected));
                cases.add(new Failure("UPDATE " + table + " SET name = 'x' WHERE " + where, expected));
                cases.add(new Failure("DELETE FROM " + table + " WHERE " + where, expected));
            }
            for (String where : List.of("name = 5", "name > 5", "name < 5")) {
                cases.add(new Failure("SELECT * FROM " + table + " WHERE " + where, text));
                cases.add(new Failure("UPDATE " + table + " SET id = 77 WHERE " + where, text));
                cases.add(new Failure("DELETE FROM " + table + " WHERE " + where, text));
            }
            cases.add(new Failure("INSERT INTO " + table + " (id, age, name) VALUES ('50', 1, 'a')", number));
            cases.add(new Failure("INSERT INTO " + table + " (id, age, name) VALUES (50, 1, 5)", text));
            cases.add(new Failure("UPDATE " + table + " SET id = '50'", number));
            cases.add(new Failure("UPDATE " + table + " SET age = 1, name = 5", text));
        }
        return failures(cases);
    }

    @TestFactory
    @DisplayName("the same column twice is an error and nothing changes")
    Stream<DynamicTest> duplicateColumns() {
        List<Failure> cases = new ArrayList<>();
        for (String sql : List.of(
                "INSERT INTO t (id, id, name) VALUES (50, 60, 'dup')",
                "INSERT INTO t (id, ID) VALUES (50, 60)",
                "INSERT INTO t (name, id, `name`) VALUES ('a', 50, 'b')",
                "UPDATE t SET id = 50, id = 60",
                "UPDATE t SET name = 'a', `NAME` = 'b' WHERE id = 1",
                "UPDATE e SET id = 50, Id = 60",
                "CREATE TABLE c (a INT, a INT)",
                "CREATE TABLE c (a INT, A VARCHAR(5))",
                "CREATE TABLE c (a INT, b INT, `a` INT)")) {
            cases.add(new Failure(sql, List.of("Duplicate column")));
        }
        return failures(cases);
    }

    @TestFactory
    @DisplayName("an index has exactly one column")
    Stream<DynamicTest> indexOfTwoColumns() {
        return failures(List.of(
                new Failure("CREATE INDEX x ON t (id, name)", List.of("Unsupported SQL")),
                new Failure("CREATE UNIQUE INDEX x ON t (age, id)", List.of("Unsupported SQL"))));
    }

    @Test
    @DisplayName("SELECT may name a column twice")
    void selectTwice() {
        Path dir = createDatabase(tempDir.resolve("twice"));
        QueryEngineImpl engine = new QueryEngineImpl(dir.toFile());
        try {
            TableDto result = engine.doQuery("SELECT id, ID FROM t WHERE id = 1");
            assertEquals(List.of("id", "id"), result.getColumnNames());
            assertEquals(List.of(List.of("1", "1")), result.getRows());
        } finally {
            engine.close();
        }
    }

    private record Failure(String sql, List<String> messageParts) {
    }

    /**
     * Each statement runs on its own copy of a database. It must return an error with these parts,
     * print nothing to stderr, and leave every file as an open and close alone would.
     */
    private Stream<DynamicTest> failures(List<Failure> cases) {
        Path template = createDatabase(tempDir.resolve("template"));
        Map<String, String> control = bytes(template);
        List<DynamicTest> tests = new ArrayList<>();
        for (int i = 0; i < cases.size(); i++) {
            Failure failure = cases.get(i);
            Path dir = tempDir.resolve("case" + i);
            tests.add(DynamicTest.dynamicTest(i + " " + failure.sql(), () -> {
                copy(template, dir);
                QueryEngineImpl engine = new QueryEngineImpl(dir.toFile());
                PrintStream err = System.err;
                ByteArrayOutputStream printed = new ByteArrayOutputStream();
                TableDto result;
                try {
                    System.setErr(new PrintStream(printed, true, StandardCharsets.UTF_8));
                    String sql = failure.sql();
                    result = sql.startsWith("SELECT") ? engine.doQuery(sql)
                            : sql.contains("INDEX") ? engine.doCreateIndex(sql) : engine.doUpdate(sql);
                } finally {
                    System.setErr(err);
                    engine.close();
                }
                String message = result.getErrorMessage();
                assertNotNull(message, "error");
                assertAll(
                        () -> assertTrue(failure.messageParts().stream().allMatch(message::contains),
                                message + " should contain " + failure.messageParts()),
                        () -> assertEquals("", printed.toString(StandardCharsets.UTF_8), "stderr"),
                        () -> assertEquals(control, bytes(dir), "files after close"));
            }));
        }
        return tests.stream();
    }

    /** t has three rows and a unique index on id; e is empty. */
    private static Path createDatabase(Path dir) {
        QueryEngineImpl engine = new QueryEngineImpl(dir.toFile());
        try {
            for (String table : List.of("t", "e")) {
                ok(engine, "CREATE TABLE " + table + " (id INT, age INT, name VARCHAR(20))");
                index(engine, "CREATE UNIQUE INDEX i_" + table + " ON " + table + " (id)");
            }
            for (int i : List.of(1, 5, 9)) {
                ok(engine, "INSERT INTO t (id, age, name) VALUES (" + i + ", " + i + ", '" + i + "')");
            }
        } finally {
            engine.close();
        }
        new QueryEngineImpl(dir.toFile()).close();
        return dir;
    }

    private static void createAndClose(Path dir, String... statements) {
        QueryEngineImpl engine = new QueryEngineImpl(dir.toFile());
        try {
            for (String sql : statements) {
                ok(engine, sql);
            }
        } finally {
            engine.close();
        }
    }

    /** Renames the columns of table t (rows are stored by position) and sets its index definitions. */
    private static void rewriteCatalog(Path dir, List<String> names, List<IndexDef> indexes) throws IOException {
        CatalogStore store = new CatalogStore(dir);
        TableDef table = store.load().tables().get(0);
        List<ColumnDef> columns = new ArrayList<>();
        for (int i = 0; i < names.size(); i++) {
            ColumnDef old = table.columns().get(i);
            columns.add(new ColumnDef(names.get(i), old.type(), old.maxLength()));
        }
        store.save(new Catalog(List.of(new TableDef(table.name(), columns, indexes))));
    }

    private static void ok(QueryEngineImpl engine, String sql) {
        assertNull(engine.doUpdate(sql).getErrorMessage(), sql);
    }

    private static void index(QueryEngineImpl engine, String sql) {
        assertNull(engine.doCreateIndex(sql).getErrorMessage(), sql);
    }

    private static List<List<String>> rows(QueryEngineImpl engine, String table, String where) {
        TableDto result = engine.doQuery("SELECT * FROM " + table + " WHERE " + where);
        assertNull(result.getErrorMessage(), where);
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

    private static void copy(Path from, Path to) throws IOException {
        Files.createDirectories(to);
        try (Stream<Path> list = Files.list(from)) {
            for (Path file : list.toList()) {
                Files.copy(file, to.resolve(file.getFileName()));
            }
        }
    }
}
