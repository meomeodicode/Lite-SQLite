package lite.sqlite.server.queryengine;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assumptions.assumeFalse;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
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
import lite.sqlite.server.storage.BasicFileManager;
import lite.sqlite.server.storage.buffer.BufferPool;
import lite.sqlite.server.storage.io.RandomAccessFileIO;
import lite.sqlite.server.storage.record.DataType;
import lite.sqlite.server.storage.record.Record;
import lite.sqlite.server.storage.record.Schema;
import lite.sqlite.server.storage.table.Table;

/**
 * Spec 003 S3.6: what an engine without the name and length rules could have written still opens.
 * The tables are written below the SQL layer, which has none of those rules.
 */
@DisplayName("Databases from before the name and length rules E2E")
class OldDatabaseE2ETest {

    @TempDir
    Path tempDir;

    private static final List<ColumnDef> COLUMNS = List.of(
            new ColumnDef("id", DataType.INTEGER, 0), new ColumnDef("v", DataType.VARCHAR, 20));

    @TestFactory
    @DisplayName("a table whose name is now refused is read and written by its backticked name")
    Stream<DynamicTest> oddTableNames() {
        List<String> names = List.of("my table", "caf\u00e9", "a-b", "1st", "order.items", "a$b");
        return names.stream().map(name -> DynamicTest.dynamicTest(name, () -> {
            Path dir = Files.createDirectory(tempDir.resolve("odd" + names.indexOf(name)));
            TableDef def = new TableDef(name, COLUMNS, List.of(new IndexDef("by_id", "id", true, 100)));
            write(dir, def, new Object[] {1, "one"});
            save(dir, def);
            String t = "`" + name + "`";

            QueryEngineImpl engine = new QueryEngineImpl(dir.toFile());
            try {
                assertEquals(List.of(List.of("1", "one")), rows(engine, "SELECT * FROM " + t + " WHERE id = 1"));
                ok(engine, "INSERT INTO " + t + " (id, v) VALUES (2, 'two')");
                ok(engine, "UPDATE " + t + " SET v = 'uno' WHERE id = 1");
                assertNull(engine.doCreateIndex("CREATE INDEX by_v ON " + t + " (v)").getErrorMessage());
                // The new rules apply to the new table only; saving the catalog keeps the old one.
                ok(engine, "CREATE TABLE fresh (id INT)");
            } finally {
                engine.close();
            }
            QueryEngineImpl reopened = new QueryEngineImpl(dir.toFile());
            try {
                assertEquals(List.of(List.of("1", "uno"), List.of("2", "two")), rows(reopened, "SELECT * FROM " + t));
                assertEquals(List.of(List.of("2", "two")), rows(reopened, "SELECT * FROM " + t + " WHERE v = 'two'"));
                assertEquals(List.of(), rows(reopened, "SELECT * FROM fresh"));
            } finally {
                reopened.close();
            }
        }));
    }

    @Test
    @DisplayName("two tables that differ only by case stay two tables, and no third can be made")
    void tablesThatDifferOnlyByCase() throws IOException {
        Path dir = Files.createDirectory(tempDir.resolve("twins"));
        Files.createFile(dir.resolve("probe"));
        assumeFalse(Files.exists(dir.resolve("PROBE")), "this file system cannot hold Users.tbl and users.tbl");
        Files.delete(dir.resolve("probe"));
        TableDef upper = new TableDef("Users", COLUMNS, List.of());
        TableDef lower = new TableDef("users", COLUMNS, List.of());
        write(dir, upper, new Object[] {1, "upper"});
        write(dir, lower, new Object[] {2, "lower"});
        save(dir, upper, lower);

        QueryEngineImpl engine = new QueryEngineImpl(dir.toFile());
        try {
            assertNotNull(engine.doUpdate("CREATE TABLE USERS (id INT)").getErrorMessage());
            ok(engine, "INSERT INTO Users (id, v) VALUES (3, 'u')");
            ok(engine, "INSERT INTO users (id, v) VALUES (4, 'l')");
        } finally {
            engine.close();
        }
        QueryEngineImpl reopened = new QueryEngineImpl(dir.toFile());
        try {
            assertEquals(List.of(List.of("1", "upper"), List.of("3", "u")), rows(reopened, "SELECT * FROM Users"));
            assertEquals(List.of(List.of("2", "lower"), List.of("4", "l")), rows(reopened, "SELECT * FROM users"));
        } finally {
            reopened.close();
        }
    }

    @Test
    @DisplayName("a VARCHAR(500) column takes up to 255 bytes and 500 characters")
    void columnLongerThanARowCanHold() throws IOException {
        Path dir = Files.createDirectory(tempDir.resolve("wide"));
        TableDef def = new TableDef("t", List.of(new ColumnDef("id", DataType.INTEGER, 0),
                new ColumnDef("v", DataType.VARCHAR, 500)), List.of());
        write(dir, def, new Object[] {1, "old"});
        save(dir, def);

        QueryEngineImpl engine = new QueryEngineImpl(dir.toFile());
        try {
            ok(engine, "INSERT INTO t (id, v) VALUES (2, '" + "a".repeat(255) + "')");
            ok(engine, "INSERT INTO t (id, v) VALUES (3, '" + "\u00e9".repeat(127) + "')");
            for (String tooLong : List.of("a".repeat(256), "a".repeat(501), "\u00e9".repeat(128))) {
                String error = engine.doUpdate("INSERT INTO t (id, v) VALUES (4, '" + tooLong + "')").getErrorMessage();
                assertNotNull(error, tooLong.length() + " characters");
            }
        } finally {
            engine.close();
        }
        QueryEngineImpl reopened = new QueryEngineImpl(dir.toFile());
        try {
            assertEquals(List.of(List.of("1", "old"), List.of("2", "a".repeat(255)), List.of("3", "\u00e9".repeat(127))),
                    rows(reopened, "SELECT * FROM t"));
        } finally {
            reopened.close();
        }
    }

    @Test
    @DisplayName("a stored string longer than its column is read, found and kept by an UPDATE of another column")
    void storedStringLongerThanItsColumn() throws IOException {
        Path dir = Files.createDirectory(tempDir.resolve("long"));
        TableDef def = new TableDef("t", List.of(new ColumnDef("id", DataType.INTEGER, 0),
                new ColumnDef("v", DataType.VARCHAR, 3)), List.of(new IndexDef("by_v", "v", true, 100)));
        String stored = "much too long";
        write(dir, def, new Object[] {1, stored});
        save(dir, def);

        QueryEngineImpl engine = new QueryEngineImpl(dir.toFile());
        try {
            ok(engine, "UPDATE t SET id = 2 WHERE v = '" + stored + "'");
            assertNotNull(engine.doUpdate("UPDATE t SET v = '" + stored + "'").getErrorMessage(),
                    "assigned again, it must fit");
        } finally {
            engine.close();
        }
        QueryEngineImpl reopened = new QueryEngineImpl(dir.toFile());
        try {
            assertEquals(List.of(List.of("2", stored)), rows(reopened, "SELECT * FROM t WHERE v = '" + stored + "'"));
            ok(reopened, "UPDATE t SET v = 'ok' WHERE id = 2");
            assertEquals(List.of(List.of("2", "ok")), rows(reopened, "SELECT * FROM t"));
        } finally {
            reopened.close();
        }
    }

    /** Writes the table's file as the engine would have, but without SQL and without a log. */
    private static void write(Path dir, TableDef def, Object[]... rows) throws IOException {
        BasicFileManager files = new BasicFileManager(dir.toFile(), null, RandomAccessFileIO.PROVIDER);
        try {
            BufferPool pool = new BufferPool(10, files, lsn -> { });
            Schema schema = new Schema();
            def.columns().forEach(column -> schema.addColumn(column.name(), column.type(), column.maxLength()));
            Table table = new Table(schema, pool, def.name(), files);
            files.initializePhysicalTable(table);
            table.buildFreeSpaceMap();
            for (Object[] row : rows) {
                table.insertRecord(new Record(row));
            }
            pool.flushAll();
        } finally {
            files.close();
        }
    }

    private static void save(Path dir, TableDef... tables) throws IOException {
        new CatalogStore(dir).save(new Catalog(new ArrayList<>(List.of(tables))));
    }

    private static void ok(QueryEngineImpl engine, String sql) {
        assertNull(engine.doUpdate(sql).getErrorMessage(), sql);
    }

    private static List<List<String>> rows(QueryEngineImpl engine, String sql) {
        TableDto result = engine.doQuery(sql);
        assertNull(result.getErrorMessage(), sql);
        return result.getRows();
    }
}
