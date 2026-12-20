package lite.sqlite.server.queryengine;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import lite.sqlite.server.storage.Page;

/**
 * US3-1 end to end (D-016): an UPDATE that changes more blocks than the 50-frame pool holds fails
 * with "statement too large", writes no changed page, and leaves every row as it was.
 */
@DisplayName("Statement too large E2E")
class StatementTooLargeE2ETest {

    private static final int ROWS = 55; // one row per block, more blocks than the pool's 50 frames

    @TempDir
    Path tempDir;

    private QueryEngineImpl engine;

    @AfterEach
    void tearDown() {
        if (engine != null) {
            engine.close();
        }
    }

    @Test
    void updateOverMoreBlocksThanThePoolFailsAndChangesNothing() throws IOException {
        File dbDirectory = tempDir.resolve("database").toFile();
        Path tbl = dbDirectory.toPath().resolve("wide.tbl");
        engine = new QueryEngineImpl(dbDirectory);
        String columns = IntStream.range(0, 15).mapToObj(i -> "c" + i).collect(Collectors.joining(", "));
        String value = "'" + "x".repeat(250) + "'";
        String values = IntStream.range(0, 15).mapToObj(i -> value).collect(Collectors.joining(", "));
        ok("CREATE TABLE wide (" + columns.replace(",", " VARCHAR(255),") + " VARCHAR(255))");
        for (int row = 0; row < ROWS; row++) {
            ok("INSERT INTO wide (" + columns + ") VALUES (" + values + ")");
        }
        assertEquals((long) ROWS * Page.PAGE_SIZE, Files.size(tbl), "precondition: one row per block");
        engine.close(); // a commit no longer writes pages, so close to get every committed row into the file
        engine = new QueryEngineImpl(dbDirectory);
        byte[] before = Files.readAllBytes(tbl);

        String error = engine.doUpdate("UPDATE wide SET c0 = 'y'").getErrorMessage();

        assertNotNull(error, "an UPDATE over " + ROWS + " blocks cannot fit a 50-frame pool under no-steal");
        assertTrue(error.contains("statement too large"), "unexpected cause: " + error);
        assertEquals(0, engine.doQuery("SELECT * FROM wide WHERE c0 = 'y'").getRows().size(), "rows in memory");
        engine.close();
        engine = null;
        assertArrayEquals(before, Files.readAllBytes(tbl), "a changed page reached the file");
    }

    private void ok(String sql) {
        assertNull(engine.doUpdate(sql).getErrorMessage(), sql);
    }
}
