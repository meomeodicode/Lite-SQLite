package lite.sqlite.server.queryengine;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.util.Comparator;
import java.util.List;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** B16 (deferred, D-033): a row may be refused growth, but the refusal must not damage anything. */
@DisplayName("Row growth E2E")
class RowGrowthE2ETest {

    private static final String LONG = "y".repeat(200);

    @TempDir
    Path tempDir;

    private QueryEngineImpl open() {
        return new QueryEngineImpl(tempDir.resolve("db").toFile());
    }

    private static QueryEngineImpl twoRows(QueryEngineImpl engine) {
        assertNull(engine.doUpdate("CREATE TABLE t (id INT, v VARCHAR(255))").getErrorMessage());
        assertNull(engine.doCreateIndex("CREATE UNIQUE INDEX by_id ON t (id)").getErrorMessage());
        assertNull(engine.doCreateIndex("CREATE INDEX by_v ON t (v)").getErrorMessage());
        assertNull(engine.doUpdate("INSERT INTO t (id, v) VALUES (1, 'x')").getErrorMessage());
        assertNull(engine.doUpdate("INSERT INTO t (id, v) VALUES (2, 'x')").getErrorMessage());
        return engine;
    }

    private static String set(QueryEngineImpl engine, String value) {
        return engine.doUpdate("UPDATE t SET v = '" + value + "'").getErrorMessage();
    }

    private static void check(QueryEngineImpl engine, String value) {
        List<List<String>> rows = List.of(List.of("1", value), List.of("2", value));
        assertEquals(rows, engine.doQuery("SELECT * FROM t").getRows());
        List<List<String>> byValue = engine.doQuery("SELECT * FROM t WHERE v = '" + value + "'").getRows();
        assertEquals(rows, byValue.stream().sorted(Comparator.comparing(row -> row.get(0))).toList());
        assertEquals(List.of(), engine.doQuery("SELECT * FROM t WHERE v = '" + (value.equals(LONG) ? "x" : LONG) + "'").getRows());
        for (List<String> row : rows) {
            assertEquals(List.of(row), engine.doQuery("SELECT * FROM t WHERE id = " + row.get(0)).getRows());
        }
    }

    @Test
    @DisplayName("rows grow while the page has room")
    void growsWithRoom() {
        QueryEngineImpl engine = twoRows(open());
        try {
            // One round takes 412 bytes from the free space of the page, which starts at about 4,000.
            for (int round = 1; round <= 9; round++) {
                assertNull(set(engine, LONG), "round " + round);
                check(engine, LONG);
                assertNull(set(engine, "x"), "round " + round);
            }
        } finally {
            engine.close();
        }
        engine = open();
        try {
            check(engine, "x");
        } finally {
            engine.close();
        }
    }

    /** When B16 is fixed no round fails any more: then this test should expect that instead. */
    @Test
    @DisplayName("a refused growth, half way through a statement, changes no row and no index, also after reopening")
    void refusedGrowthChangesNothing() {
        QueryEngineImpl engine = twoRows(open());
        String error = null;
        try {
            for (int round = 1; round <= 50 && error == null; round++) {
                error = set(engine, LONG);
                if (error == null) {
                    assertNull(set(engine, "x"));
                }
            }
            assertNotNull(error, "B16 is fixed: change this test");
            assertTrue(error.contains("slot 1"), "the first row must have grown already, or no undo is tested: " + error);
            check(engine, "x");
        } finally {
            engine.close();
        }
        engine = open();
        try {
            check(engine, "x");
            assertNull(engine.doUpdate("INSERT INTO t (id, v) VALUES (3, 'z')").getErrorMessage(), "still writable");
        } finally {
            engine.close();
        }
    }
}
