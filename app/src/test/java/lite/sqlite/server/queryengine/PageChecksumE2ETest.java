package lite.sqlite.server.queryengine;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.File;
import java.io.RandomAccessFile;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import lite.sqlite.cli.TableDto;

/**
 * T0.3 E2E (check A1): a byte flipped on disk makes SELECT fail loudly, naming the file and block,
 * instead of returning wrong data. The unit test covers all 4096 offsets; this one proves the
 * check is wired into the real read path, at a few offsets in different regions of the page.
 */
@DisplayName("Page checksum E2E (T0.3)")
class PageChecksumE2ETest {

    @TempDir
    Path tempDir;

    private File dbDirectory;
    private QueryEngineImpl engine;

    @BeforeEach
    void setUp() throws Exception {
        dbDirectory = tempDir.resolve("database").toFile();
        QueryEngineImpl writer = new QueryEngineImpl(dbDirectory);
        assertNull(writer.doUpdate("CREATE TABLE t (id INTEGER, name VARCHAR(20))").getErrorMessage());
        assertNull(writer.doUpdate("INSERT INTO t (id, name) VALUES (1, 'alice')").getErrorMessage());
        assertNull(writer.doUpdate("INSERT INTO t (id, name) VALUES (2, 'bob')").getErrorMessage());
        writer.close();
    }

    @AfterEach
    void tearDown() throws Exception {
        if (engine != null) {
            engine.close();
        }
    }

    private void flipByte(long offset) throws Exception {
        try (RandomAccessFile file = new RandomAccessFile(dbDirectory.toPath().resolve("t.tbl").toFile(), "rw")) {
            file.seek(offset);
            int b = file.read();
            file.seek(offset);
            file.write(b ^ 0x01);
        }
    }

    @Test
    @DisplayName("no flip: rows come back after reopen")
    void cleanPageReadsBack() {
        engine = new QueryEngineImpl(dbDirectory);
        assertEquals(List.of(List.of("1", "alice"), List.of("2", "bob")), engine.doQuery("SELECT * FROM t").getRows());
    }

    /** 0: record count; 17: inside the checksum; 40: slot directory; 4090: record data at the page end. */
    @Test
    @DisplayName("flipped byte: SELECT errors and names t.tbl block 0")
    void flippedByteIsReported() throws Exception {
        for (long offset : new long[] {0, 17, 40, 4090}) {
            flipByte(offset);
            engine = new QueryEngineImpl(dbDirectory);

            TableDto result = engine.doQuery("SELECT * FROM t");

            String error = result.getErrorMessage();
            assertNotNull(error, "offset " + offset + ": SELECT returned rows from a corrupted page: " + result.getRows());
            assertTrue(error.contains("corrupt page") && error.contains("t.tbl block 0"),
                    "offset " + offset + ": error does not name the page: " + error);
            engine.close();
            engine = null;
            flipByte(offset); // undo, so the next offset starts from a good page
        }
    }

    @Test
    @DisplayName("flipped byte: INSERT errors, names the page, and leaves the file unchanged")
    void insertNamesCorruptPage() throws Exception {
        flipByte(4090);
        Path tbl = dbDirectory.toPath().resolve("t.tbl");
        byte[] before = Files.readAllBytes(tbl);
        engine = new QueryEngineImpl(dbDirectory);

        String error = engine.doUpdate("INSERT INTO t (id, name) VALUES (3, 'carol')").getErrorMessage();

        assertNotNull(error, "INSERT succeeded on a corrupted page");
        assertTrue(error.contains("corrupt page") && error.contains("t.tbl block 0"),
                "error does not name the page: " + error);
        engine.close();
        engine = null;
        assertArrayEquals(before, Files.readAllBytes(tbl), "a failed INSERT changed the file");
    }

    @Test
    @DisplayName("a directory from before T0.3 (catalog v1) is refused with the version in the message")
    void oldFormatDirectoryIsRefused() throws Exception {
        Path catalog = dbDirectory.toPath().resolve("catalog.dat");
        byte[] bytes = Files.readAllBytes(catalog);
        bytes[4] = 0; // version is the short after the 4-byte magic
        bytes[5] = 1;
        Files.write(catalog, bytes);

        Exception e = assertThrows(Exception.class, () -> new QueryEngineImpl(dbDirectory));
        Throwable cause = e.getCause() != null ? e.getCause() : e;
        assertTrue(cause.getMessage().contains("unsupported catalog version 1"), cause.getMessage());
    }
}
