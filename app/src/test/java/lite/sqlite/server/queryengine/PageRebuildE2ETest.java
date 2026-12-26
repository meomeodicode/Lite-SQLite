package lite.sqlite.server.queryengine;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.stream.IntStream;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import lite.sqlite.server.storage.Page;

/**
 * US4 scenario 4, D-023: a table page half-written by a power cut comes back from its history in the
 * log, with every acknowledged row, and the index agrees with it.
 */
@DisplayName("Rebuilding a half-written page")
class PageRebuildE2ETest {

    private static final String PAD = "x".repeat(200);

    @TempDir
    Path tempDir;

    private Path db;
    /** The table file after 30 rows (blocks 0 and 1), and after 35 rows: block 1 changed between them. */
    private byte[] older;
    private byte[] newer;

    @BeforeEach
    void twoVersionsOfTheTable() {
        db = tempDir.resolve("db");
        QueryEngineImpl engine = new QueryEngineImpl(db.toFile());
        ok(engine, "CREATE TABLE t (id INTEGER, pad VARCHAR(255))");
        assertNull(engine.doCreateIndex("CREATE UNIQUE INDEX idx_id ON t (id)").getErrorMessage());
        insert(engine, 1, 30);
        engine.close();
        older = read();
        engine = new QueryEngineImpl(db.toFile());
        insert(engine, 31, 35);
        engine.close();
        newer = read();
        assertEquals(2 * Page.PAGE_SIZE, newer.length, "precondition: two blocks");
        assertFalse(Arrays.equals(block(older, 1), block(newer, 1)), "precondition: block 1 changed");
    }

    @Test
    @DisplayName("block 1 torn at every sector boundary, either half new: every row is back")
    void tornPageIsRebuilt() throws IOException {
        for (int sectors = 1; sectors < Page.PAGE_SIZE / 512; sectors++) {
            for (boolean newFirst : new boolean[] {true, false}) {
                byte[] torn = newer.clone();
                int cut = Page.PAGE_SIZE + sectors * 512;
                System.arraycopy(newFirst ? older : newer, cut, torn, cut, 2 * Page.PAGE_SIZE - cut);
                System.arraycopy(newFirst ? newer : older, Page.PAGE_SIZE, torn, Page.PAGE_SIZE, cut - Page.PAGE_SIZE);
                if (Arrays.equals(block(torn, 1), block(newer, 1)) || Arrays.equals(block(torn, 1), block(older, 1))) {
                    continue; // the two versions are equal in this range: not torn
                }
                Files.write(db.resolve("t.tbl"), torn);

                assertAllRows("torn after " + sectors + " sectors, new part first: " + newFirst);
            }
        }
    }

    @Test
    @DisplayName("a partial last block (the file ends inside block 1): every row is back")
    void partialLastBlockIsRebuilt() throws IOException {
        for (int length : new int[] {Page.PAGE_SIZE + 512, Page.PAGE_SIZE + 1536, 2 * Page.PAGE_SIZE - 512}) {
            Files.write(db.resolve("t.tbl"), Arrays.copyOf(newer, length));

            assertAllRows("file of " + length + " bytes");
        }
    }

    private void assertAllRows(String when) throws IOException {
        QueryEngineImpl engine = new QueryEngineImpl(db.toFile());
        try {
            var result = engine.doQuery("SELECT * FROM t");
            assertNull(result.getErrorMessage(), when);
            assertEquals(IntStream.rangeClosed(1, 35).mapToObj(String::valueOf).toList(),
                    result.getRows().stream().map(row -> row.get(0)).sorted((a, b) -> Integer.parseInt(a) - Integer.parseInt(b)).toList(), when);
            assertNotNull(engine.doUpdate("INSERT INTO t (id, pad) VALUES (33, 'again')").getErrorMessage(),
                    when + ": the index knows the rebuilt rows");
        } finally {
            engine.close();
        }
        assertEquals(List.of(true, true), List.of(Page.PAGE_SIZE * 2 == read().length, new Page(block(read(), 1)).verifyChecksum()),
                when + ": the page on disk is whole and valid again");
    }

    private byte[] read() {
        try {
            return Files.readAllBytes(db.resolve("t.tbl"));
        } catch (IOException e) {
            throw new AssertionError(e);
        }
    }

    private static byte[] block(byte[] file, int block) {
        return Arrays.copyOfRange(file, block * Page.PAGE_SIZE, (block + 1) * Page.PAGE_SIZE);
    }

    private static void insert(QueryEngineImpl engine, int from, int to) {
        for (int id = from; id <= to; id++) {
            ok(engine, "INSERT INTO t (id, pad) VALUES (" + id + ", '" + PAD + "')");
        }
    }

    private static void ok(QueryEngineImpl engine, String sql) {
        assertNull(engine.doUpdate(sql).getErrorMessage(), sql);
    }
}
