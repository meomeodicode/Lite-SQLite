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
        pool.own(block, STATEMENT);
        page.setInt(100, 4242);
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
        assertEquals(POOL, pool.restore(STATEMENT), "abort restores every owned frame");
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

    // ---- slice B, D-024: abort restores a copy kept in memory ----

    /** Changes {@code block} as an earlier, committed statement; the change exists only in memory. */
    private void commitInMemory(Block block, int value) throws IOException {
        Page page = pool.pinBlock(block);
        pool.own(block, STATEMENT - 1);
        page.setInt(100, value);
        pool.releaseOwnership(STATEMENT - 1);
        pool.unpinBlock(block);
    }

    private int valueOf(Block block) throws IOException {
        int value = pool.pinBlock(block).getInt(100);
        pool.unpinBlock(block);
        return value;
    }

    @Test
    @DisplayName("abort brings back committed changes that were never written, and they are still due to be written")
    void abortKeepsCommittedChangesThatAreNotOnDisk() throws IOException {
        Block block = new Block(FILE, 0);
        commitInMemory(block, 11);
        change(0);

        assertEquals(1, pool.restore(STATEMENT));

        assertEquals(11, valueOf(block), "the committed change was lost with the failed one");
        assertEquals(0, io.countSuffix(".tbl", Op.WRITE), "precondition: it exists only in memory");
        pool.flushAll();
        assertEquals(1, io.countSuffix(".tbl", Op.WRITE), "the restored page must still be dirty");
        assertEquals(11, valueInFile(block));
    }

    private int valueInFile(Block block) throws IOException {
        Page page = new Page();
        files.read(block, page);
        return page.getInt(100);
    }

    @Test
    @DisplayName("a page that was clean before the failed statement is clean again")
    void abortLeavesACleanPageClean() throws IOException {
        change(0);
        pool.restore(STATEMENT);

        pool.flushAll();

        assertEquals(0, io.countSuffix(".tbl", Op.WRITE), "nothing changed, so nothing to write");
    }

    @Test
    @DisplayName("abort goes back to before the statement's first change, not its last")
    void abortUndoesEveryChangeOfTheStatement() throws IOException {
        Block block = new Block(FILE, 0);
        commitInMemory(block, 11);
        change(0);
        change(0);

        pool.restore(STATEMENT);

        assertEquals(11, valueOf(block));
    }

    @Test
    @DisplayName("each statement starts from a fresh copy: a commit in between is not undone")
    void copyIsDroppedAtCommit() throws IOException {
        Block block = new Block(FILE, 0);
        commitInMemory(block, 11);
        commitInMemory(block, 22);
        change(0);

        pool.restore(STATEMENT);

        assertEquals(22, valueOf(block));
    }

    @Test
    @DisplayName("abort restores only its own statement's pages")
    void abortLeavesOtherStatementsAlone() throws IOException {
        Block other = new Block(FILE, 1);
        Page page = pool.pinBlock(other);
        pool.own(other, STATEMENT + 1);
        page.setInt(100, 33);
        pool.unpinBlock(other);
        change(0);

        assertEquals(1, pool.restore(STATEMENT));

        assertEquals(33, valueOf(other));
        assertThrows(IllegalStateException.class, () -> pool.own(other, STATEMENT), "still owned by the other statement");
    }

    @Test
    @DisplayName("abort while the page is pinned: same page object, same pins, so it cannot be evicted under its user")
    void abortKeepsPins() throws IOException {
        Block block = new Block(FILE, 0);
        Page page = pool.pinBlock(block);
        pool.pinBlock(block);
        pool.own(block, STATEMENT);
        page.setInt(100, 4242);

        pool.restore(STATEMENT);

        assertEquals(0, page.getInt(100), "the user's page object shows the restored bytes");
        pool.unpinBlock(block); // one of two pins left
        for (int i = 1; i < POOL; i++) {
            pool.pinBlock(new Block(FILE, i));
        }
        assertThrows(StatementTooLargeException.class, () -> pool.pinBlock(new Block(FILE, POOL)),
                "every frame is pinned, so nothing may be evicted");
        pool.unpinBlock(block);
        pool.pinBlock(new Block(FILE, POOL)); // now block 0 can go
        pool.unpinBlock(new Block(FILE, POOL));
        assertEquals(0, valueOf(block));
    }
}
