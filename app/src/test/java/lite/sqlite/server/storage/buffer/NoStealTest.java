package lite.sqlite.server.storage.buffer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.io.IOException;
import java.nio.file.Path;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import lite.sqlite.server.storage.BasicFileManager;
import lite.sqlite.server.storage.Block;
import lite.sqlite.server.storage.Page;
import lite.sqlite.server.storage.io.RandomAccessFileIO;
import lite.sqlite.testing.RecordingIO;
import lite.sqlite.testing.RecordingIO.Op;

/**
 * US3-1, FR-007, SC-004: a page holding uncommitted changes is never written. When every frame is
 * owned by the running statement, the next pin fails instead of evicting one (D-016), and abort
 * leaves the blocks as they are on disk.
 */
@DisplayName("No-steal")
class NoStealTest {

    private static final int POOL = 3;
    private static final long STATEMENT = 7;
    private static final String FILE = "t.tbl";

    @TempDir
    Path dir;

    private RecordingIO io;
    private BasicFileManager files;
    private BufferPool pool;

    @BeforeEach
    void setUp() throws IOException {
        io = new RecordingIO(RandomAccessFileIO.PROVIDER);
        files = new BasicFileManager(dir.toFile(), null, io);
        for (int i = 0; i <= POOL; i++) {
            files.append(FILE);
        }
        pool = new BufferPool(POOL, files);
        io.clear();
    }

    @AfterEach
    void tearDown() throws IOException {
        files.close();
    }

    /** Pins {@code block}, changes a byte as statement {@link #STATEMENT}, and unpins it. */
    private void change(int blockNum) throws IOException {
        Block block = new Block(FILE, blockNum);
        Page page = pool.pinBlock(block);
        page.setInt(100, 4242);
        pool.markDirty(block, STATEMENT);
        pool.unpinBlock(block);
    }

    @Test
    @DisplayName("N+1 owned blocks: StatementTooLargeException, no page written, abort restores")
    void statementLargerThanPoolFailsWithoutWriting() throws IOException {
        for (int i = 0; i < POOL; i++) {
            change(i);
        }

        assertThrows(StatementTooLargeException.class, () -> change(POOL));

        assertEquals(0, io.countSuffix(".tbl", Op.WRITE), "an uncommitted page reached the file");
        assertEquals(POOL, pool.discard(STATEMENT), "abort drops every owned frame");
        for (int i = 0; i <= POOL; i++) {
            Block block = new Block(FILE, i);
            assertEquals(0, pool.pinBlock(block).getInt(100), "block " + i + " after abort");
            pool.unpinBlock(block);
        }
    }

    @Test
    @DisplayName("flushAll during a statement writes none of its pages")
    void flushSkipsOwnedFrames() throws IOException {
        change(0);
        Block committed = new Block(FILE, 1);
        pool.pinBlock(committed).setInt(100, 1);
        pool.markDirtyBlock(committed);
        pool.unpinBlock(committed);

        pool.flushAll();

        assertEquals(java.util.List.of(new RecordingIO.Call(FILE, Op.WRITE, Page.PAGE_SIZE, Page.PAGE_SIZE)),
                io.calls().stream().filter(c -> c.op() == Op.WRITE).toList(),
                "only the unowned dirty block 1 is written");
    }

    @Test
    @DisplayName("released frames can be evicted again (commit ends ownership)")
    void committedFramesAreEvictable() throws IOException {
        for (int i = 0; i < POOL; i++) {
            change(i);
        }
        pool.releaseOwnership(STATEMENT);

        Block extra = new Block(FILE, POOL);
        pool.pinBlock(extra);
        pool.unpinBlock(extra);

        assertEquals(1, io.countSuffix(".tbl", Op.WRITE), "one committed page evicted and written");
    }
}
