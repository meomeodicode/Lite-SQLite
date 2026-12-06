package lite.sqlite.server.storage.buffer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import lite.sqlite.server.storage.BasicFileManager;
import lite.sqlite.server.storage.Block;
import lite.sqlite.server.storage.Page;
import lite.sqlite.server.storage.io.RandomAccessFileIO;
import lite.sqlite.server.wal.WalRecord.PageChange;
import lite.sqlite.server.wal.WalWriter;
import lite.sqlite.testing.RecordingIO;
import lite.sqlite.testing.RecordingIO.Call;
import lite.sqlite.testing.RecordingIO.Op;

/**
 * US3-2, FR-008, SC-005: before the pool writes a page, the log is durable up to that page's
 * pageLSN. Observed as call order on one recorded disk: {@code wal.log} force before the
 * {@code .tbl} write, on eviction and on flush; no extra force when the log is already durable.
 */
@DisplayName("WAL rule")
class WalRuleTest {

    private static final String FILE = "t.tbl";

    @TempDir
    Path dir;

    private RecordingIO io;
    private BasicFileManager files;
    private WalWriter wal;
    private BufferPool pool;

    @BeforeEach
    void setUp() throws IOException {
        io = new RecordingIO(RandomAccessFileIO.PROVIDER);
        files = new BasicFileManager(dir.toFile(), null, io);
        files.append(FILE);
        files.append(FILE);
        wal = WalWriter.open(io, dir.resolve(WalWriter.FILE_NAME));
        pool = new BufferPool(1, files, wal);
    }

    @AfterEach
    void tearDown() throws IOException {
        wal.close();
        files.close();
    }

    /** A committed but unwritten change: dirty, not owned, pageLSN past what is durable. */
    private long dirtyWithUnforcedLsn(int blockNum) throws IOException {
        Block block = new Block(FILE, blockNum);
        Page page = pool.pinBlock(block);
        long lsn = wal.append(PageChange.delete(1, FILE, blockNum, 0));
        page.setLong(Page.PAGE_LSN_OFFSET, lsn);
        pool.markDirtyBlock(block);
        pool.unpinBlock(block);
        assertTrue(lsn > wal.durableLsn(), "precondition: the change is not durable yet");
        return lsn;
    }

    private static int indexOf(List<Call> calls, String file, Op op) {
        for (int i = 0; i < calls.size(); i++) {
            if (calls.get(i).file().equals(file) && calls.get(i).op() == op) {
                return i;
            }
        }
        return -1;
    }

    private void assertWalForcedBeforePageWrite(String when) {
        List<Call> calls = io.calls();
        int force = indexOf(calls, "wal.log", Op.FORCE);
        int write = indexOf(calls, FILE, Op.WRITE);
        assertTrue(write >= 0, when + ": the page was written");
        assertTrue(force >= 0 && force < write, when + ": WAL force must come before the page write: " + calls);
    }

    @Test
    void evictionForcesTheLogFirst() throws IOException {
        long lsn = dirtyWithUnforcedLsn(0);
        io.clear();

        pool.pinBlock(new Block(FILE, 1)); // pool of 1: evicts block 0

        assertWalForcedBeforePageWrite("eviction");
        assertTrue(wal.durableLsn() >= lsn);
    }

    @Test
    void flushForcesTheLogFirst() throws IOException {
        long lsn = dirtyWithUnforcedLsn(0);
        io.clear();

        pool.flushAll();

        assertWalForcedBeforePageWrite("flushAll");
        assertTrue(wal.durableLsn() >= lsn);
    }

    @Test
    void noExtraForceWhenTheLogIsAlreadyDurable() throws IOException {
        long lsn = dirtyWithUnforcedLsn(0);
        wal.forceUpTo(lsn);
        io.clear();

        pool.flushAll();

        assertEquals(0, io.count("wal.log", Op.FORCE));
        assertEquals(1, io.count(FILE, Op.WRITE));
    }
}
