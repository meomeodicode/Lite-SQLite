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
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import lite.sqlite.server.storage.Page;
import lite.sqlite.testing.PageDamage;

/**
 * UPDATE and DELETE over an unreadable block must change nothing. close() flushes every dirty page,
 * so a row changed in memory before the error would show up in the file. The damaged block always
 * has good blocks on both sides, and the whole file is compared, so neither the order of the walk
 * nor a check of only some blocks can pass. Two kinds of damage: one the checksum rejects, and one
 * only record decoding can notice.
 */
@DisplayName("UPDATE/DELETE with an unreadable block")
class UnreadableBlockStatementE2ETest {

    private static final String PAD = "x".repeat(200);

    @TempDir
    Path tempDir;

    private File dbDirectory;
    private QueryEngineImpl engine;

    @BeforeEach
    void setUp() {
        dbDirectory = tempDir.resolve("database").toFile();
        engine = new QueryEngineImpl(dbDirectory);
    }

    @AfterEach
    void tearDown() {
        if (engine != null) {
            engine.close();
        }
    }

    @Test
    @DisplayName("UPDATE, checksum mismatch in the middle block: errors, file unchanged")
    void updateWithChecksumMismatch() throws IOException {
        Path tbl = threeBlockTable();

        assertStatementChangesNothing("UPDATE t SET pad = 'changed'", tbl, flipLastByte(tbl, 1), "corrupt page");
    }

    @Test
    @DisplayName("DELETE, checksum mismatch in the middle block: errors, file unchanged")
    void deleteWithChecksumMismatch() throws IOException {
        Path tbl = threeBlockTable();

        assertStatementChangesNothing("DELETE FROM t", tbl, flipLastByte(tbl, 1), "corrupt page");
    }

    @Test
    @DisplayName("UPDATE, undecodable record in the middle block: errors, file unchanged")
    void updateWithUndecodableBlock() throws IOException {
        Path tbl = threeBlockTable();

        assertStatementChangesNothing("UPDATE t SET pad = 'changed'", tbl, breakSlot(tbl, 1), "page boundary");
    }

    @Test
    @DisplayName("DELETE, undecodable record in the middle block: errors, file unchanged")
    void deleteWithUndecodableBlock() throws IOException {
        Path tbl = threeBlockTable();

        assertStatementChangesNothing("DELETE FROM t", tbl, breakSlot(tbl, 1), "page boundary");
    }

    /**
     * With more blocks than the 50-frame pool, changed pages used to be evicted (written) while the
     * statement was still running, so cleaning up after the failure came too late. Since slice A
     * (no-steal, D-016) the DELETE fails with "statement too large" at block 50, before it reaches
     * the damaged block 52; the file must still be unchanged. (Expected cause changed from
     * "corrupt page" in slice A, T019.)
     */
    @Test
    @DisplayName("DELETE on a table larger than the buffer pool: errors, file unchanged")
    void deleteOnTableLargerThanPool() throws IOException {
        Path tbl = tableOfOneRowPerBlock(55);

        assertStatementChangesNothing("DELETE FROM wide", tbl, flipLastByte(tbl, 52), "statement too large");
    }

    private Path threeBlockTable() throws IOException {
        Path tbl = dbDirectory.toPath().resolve("t.tbl");
        run("CREATE TABLE t (id INTEGER, pad VARCHAR(255))");
        for (int id = 1; Files.size(tbl) <= 2 * Page.PAGE_SIZE; id++) {
            run("INSERT INTO t (id, pad) VALUES (" + id + ", '" + PAD + "')");
        }
        engine.close();
        engine = null;
        return tbl;
    }

    /** 15 VARCHAR columns of 250 characters make each row too big to share a page. */
    private Path tableOfOneRowPerBlock(int rows) throws IOException {
        Path tbl = dbDirectory.toPath().resolve("wide.tbl");
        String columns = IntStream.range(0, 15).mapToObj(i -> "c" + i).collect(Collectors.joining(", "));
        String value = "'" + "x".repeat(250) + "'";
        String values = IntStream.range(0, 15).mapToObj(i -> value).collect(Collectors.joining(", "));
        run("CREATE TABLE wide (" + columns.replace(",", " VARCHAR(255),") + " VARCHAR(255))");
        for (int row = 0; row < rows; row++) {
            run("INSERT INTO wide (" + columns + ") VALUES (" + values + ")");
        }
        engine.close();
        engine = null;
        assertEquals((long) rows * Page.PAGE_SIZE, Files.size(tbl), "precondition: one row per block");
        return tbl;
    }

    private void run(String sql) {
        assertNull(engine.doUpdate(sql).getErrorMessage(), sql);
    }

    private byte[] flipLastByte(Path tbl, int blockNum) throws IOException {
        byte[] bytes = Files.readAllBytes(tbl);
        bytes[(blockNum + 1) * Page.PAGE_SIZE - 1] ^= 0x01;
        Files.write(tbl, bytes);
        return bytes;
    }

    private byte[] breakSlot(Path tbl, int blockNum) throws IOException {
        byte[] bytes = Files.readAllBytes(tbl);
        PageDamage.breakFirstSlot(bytes, blockNum);
        Files.write(tbl, bytes);
        return bytes;
    }

    private void assertStatementChangesNothing(String sql, Path tbl, byte[] damaged, String expectedCause)
            throws IOException {
        engine = new QueryEngineImpl(dbDirectory);

        String error = engine.doUpdate(sql).getErrorMessage();

        assertNotNull(error, sql + " succeeded over an unreadable block");
        assertTrue(error.contains(expectedCause), "unexpected cause: " + error);
        engine.close();
        engine = null;
        assertArrayEquals(damaged, Files.readAllBytes(tbl), "the file changed although the statement failed");
    }
}
