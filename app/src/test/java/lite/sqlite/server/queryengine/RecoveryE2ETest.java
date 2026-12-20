package lite.sqlite.server.queryengine;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.File;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import lite.sqlite.events.NoOpEventEmitter;
import lite.sqlite.server.catalog.CatalogStore;
import lite.sqlite.server.storage.Page;
import lite.sqlite.server.storage.io.FileIO;
import lite.sqlite.server.storage.io.RandomAccessFileIO;
import lite.sqlite.server.wal.WalEntry;
import lite.sqlite.server.wal.WalReader;
import lite.sqlite.server.wal.WalRecord;
import lite.sqlite.server.wal.WalRecord.Commit;
import lite.sqlite.server.wal.WalRecord.PageChange;
import lite.sqlite.server.wal.WalWriter;
import lite.sqlite.testing.RecordingIO;
import lite.sqlite.testing.RecordingIO.Op;
import lite.sqlite.testing.SimulatedDisk;
import lite.sqlite.testing.SimulatedDisk.Kind;

/**
 * US1: an acknowledged write survives a power loss although no table page was ever written; opening
 * the database replays the log. Every test first checks that the rows really were missing from the
 * table file, or it would pass without recovery.
 */
@DisplayName("Recovery on open E2E")
class RecoveryE2ETest {

    private static final String PAD = "x".repeat(200);

    @TempDir
    Path tempDir;

    private Path db;
    private SimulatedDisk disk;
    private RecordingIO io;
    private QueryEngineImpl reopened;

    @BeforeEach
    void setUp() {
        db = tempDir.resolve("database");
        disk = new SimulatedDisk();
        io = new RecordingIO(disk);
    }

    @AfterEach
    void tearDown() throws Exception {
        disk.crash(); // releases the simulated disk's file handles
        if (reopened != null) {
            reopened.close();
        }
    }

    private QueryEngineImpl engine() {
        return new QueryEngineImpl(db.toFile(), new NoOpEventEmitter(), new CatalogStore(db, io), io);
    }

    private QueryEngineImpl powerLossAndReopen() throws IOException {
        disk.crash();
        reopened = new QueryEngineImpl(db.toFile());
        return reopened;
    }

    private static void ok(QueryEngineImpl engine, String sql) {
        assertNull(engine.doUpdate(sql).getErrorMessage(), sql);
    }

    private static List<List<String>> rows(QueryEngineImpl engine, String sql) {
        var result = engine.doQuery(sql);
        assertNull(result.getErrorMessage(), sql);
        return result.getRows();
    }

    private static List<WalEntry> readLog(Path directory) throws IOException {
        try (FileIO log = RandomAccessFileIO.PROVIDER.open(directory.resolve(WalWriter.FILE_NAME))) {
            return WalReader.readAll(log);
        }
    }

    @Test
    @DisplayName("INSERT, UPDATE and DELETE survive a power loss with no table page ever written")
    void acknowledgedWritesSurviveWithNoPageWritten() throws IOException {
        QueryEngineImpl engine = engine();
        ok(engine, "CREATE TABLE t (id INTEGER, name VARCHAR(20))");
        io.clear();
        ok(engine, "INSERT INTO t (id, name) VALUES (1, 'alice')");
        ok(engine, "INSERT INTO t (id, name) VALUES (2, 'bob')");
        ok(engine, "INSERT INTO t (id, name) VALUES (3, 'carol')");
        ok(engine, "UPDATE t SET name = 'a much longer name' WHERE id = 2");
        ok(engine, "DELETE FROM t WHERE id = 1");
        assertEquals(0, io.count("t.tbl", Op.WRITE), "precondition: no table page written");

        assertEquals(List.of(List.of("2", "a much longer name"), List.of("3", "carol")),
                rows(powerLossAndReopen(), "SELECT * FROM t"));
    }

    @Test
    @DisplayName("blocks the table file lost are added back, with their rows")
    void lostBlocksAreAddedBack() throws IOException {
        QueryEngineImpl engine = engine();
        ok(engine, "CREATE TABLE t (id INTEGER, pad VARCHAR(255))");
        List<List<String>> expected = new ArrayList<>();
        for (int id = 1; id <= 70; id++) { // about 19 rows per block
            ok(engine, "INSERT INTO t (id, pad) VALUES (" + id + ", '" + PAD + "')");
            expected.add(List.of(String.valueOf(id), PAD));
        }
        disk.crash();
        assertEquals(Page.PAGE_SIZE, Files.size(db.resolve("t.tbl")), "precondition: only block 0 survived");

        reopened = new QueryEngineImpl(db.toFile());

        assertEquals(expected, rows(reopened, "SELECT * FROM t"));
        ok(reopened, "INSERT INTO t (id, pad) VALUES (71, 'new')"); // the recovered table still takes writes
        assertEquals(71, rows(reopened, "SELECT * FROM t").size());
    }

    @Test
    @DisplayName("a failed statement's logged changes are not replayed, and rows around it are kept")
    void failedStatementIsNotReplayed() throws IOException {
        QueryEngineImpl engine = engine();
        ok(engine, "CREATE TABLE users (id INTEGER, email VARCHAR(30))");
        assertNull(engine.doCreateIndex("CREATE UNIQUE INDEX idx_email ON users (email)").getErrorMessage());
        ok(engine, "INSERT INTO users (id, email) VALUES (1, 'a@x.com')");
        ok(engine, "INSERT INTO users (id, email) VALUES (2, 'b@x.com')");
        assertNotNull(engine.doUpdate("UPDATE users SET email = 'same@x.com'").getErrorMessage());
        ok(engine, "INSERT INTO users (id, email) VALUES (3, 'c@x.com')"); // its fsync also persists the failed changes

        QueryEngineImpl after = powerLossAndReopen();

        List<WalEntry> log = readLog(db);
        Set<Long> committed = new HashSet<>();
        log.stream().map(WalEntry::record).filter(Commit.class::isInstance).forEach(c -> committed.add(c.statementId()));
        assertTrue(log.stream().map(WalEntry::record)
                .anyMatch(r -> r instanceof PageChange && !committed.contains(r.statementId())),
                "precondition: the durable log holds changes of the failed statement");
        assertEquals(List.of(List.of("1", "a@x.com"), List.of("2", "b@x.com"), List.of("3", "c@x.com")),
                rows(after, "SELECT * FROM users"));
    }

    /** Prediction P5: indexes built before recovery would not know the recovered rows. */
    @Test
    @DisplayName("indexes know the recovered rows: lookups find them and a duplicate key is rejected")
    void indexesMatchRecoveredRows() throws IOException {
        QueryEngineImpl engine = engine();
        ok(engine, "CREATE TABLE users (id INTEGER, city VARCHAR(20))");
        assertNull(engine.doCreateIndex("CREATE UNIQUE INDEX idx_id ON users (id)").getErrorMessage());
        assertNull(engine.doCreateIndex("CREATE INDEX idx_city ON users (city)").getErrorMessage());
        io.clear();
        ok(engine, "INSERT INTO users (id, city) VALUES (7, 'hanoi')");
        ok(engine, "INSERT INTO users (id, city) VALUES (8, 'hue')");
        ok(engine, "INSERT INTO users (id, city) VALUES (9, 'hanoi')");
        ok(engine, "UPDATE users SET city = 'hue' WHERE id = 7");
        ok(engine, "DELETE FROM users WHERE id = 8");
        assertEquals(0, io.count("users.tbl", Op.WRITE), "precondition: no table page written");

        QueryEngineImpl after = powerLossAndReopen();

        assertNotNull(after.doUpdate("INSERT INTO users (id, city) VALUES (7, 'again')").getErrorMessage(),
                "the unique index does not know the recovered row 7");
        assertEquals(List.of(List.of("7", "hue")), rows(after, "SELECT * FROM users WHERE id = 7"));
        assertEquals(List.of(), rows(after, "SELECT * FROM users WHERE id = 8"));
        assertEquals(List.of(List.of("7", "hue")), rows(after, "SELECT * FROM users WHERE city = 'hue'"));
        assertEquals(List.of(List.of("9", "hanoi")), rows(after, "SELECT * FROM users WHERE city = 'hanoi'"));
    }

    /**
     * Prediction P6. The process dies after writing the log but before its fsync, so the next open reads
     * records that only the OS cache holds. If the power fails during that open, no table page on disk may
     * hold a change the log on disk does not (research R-2).
     */
    @Test
    @DisplayName("process killed before the log fsync, then power loss during recovery: no page is ahead of the log")
    void recoveryForcesTheLogBeforeItWritesPages() throws IOException {
        QueryEngineImpl engine = engine();
        ok(engine, "CREATE TABLE t (id INTEGER, name VARCHAR(20))");
        ok(engine, "INSERT INTO t (id, name) VALUES (1, 'alice')");
        disk.beforeEachOperation(op -> {
            if (op.kind() == Kind.FORCE && op.file().endsWith(WalWriter.FILE_NAME)) {
                disk.killProcess();
            }
        });
        assertNotNull(engine.doUpdate("INSERT INTO t (id, name) VALUES (2, 'bob')").getErrorMessage());

        List<Path> images = new ArrayList<>();
        disk.beforeEachOperation(op -> takeImages(images));
        QueryEngineImpl second = engine();
        assertEquals(2, rows(second, "SELECT * FROM t").size(), "precondition: the unforced COMMIT was read back");
        disk.beforeEachOperation(op -> {});
        takeImages(images);

        boolean rowReachedATablePage = false;
        for (Path image : images) {
            List<WalEntry> log = readLog(image);
            long logEnd = log.get(log.size() - 1).lsn();
            byte[] page = Files.readAllBytes(image.resolve("t.tbl"));
            long pageLsn = ByteBuffer.wrap(page).getLong(Page.PAGE_LSN_OFFSET);
            assertTrue(pageLsn <= logEnd, image + ": page LSN " + pageLsn + " is past the log's end " + logEnd);
            rowReachedATablePage |= pageLsn > 0;
        }
        assertTrue(rowReachedATablePage, "precondition: in some image the recovered page reached the disk");
    }

    private void takeImages(List<Path> images) throws IOException {
        for (int seed = 0; seed < 16; seed++) {
            Path image = tempDir.resolve("image-" + images.size());
            disk.imageAfterPowerLoss(seed, image);
            images.add(image);
        }
    }

    @Test
    @DisplayName("a committed change for a table the catalog does not list: open refuses, files unchanged")
    void unknownTableIsRefused() throws IOException {
        crashWithOneRow();
        appendCommitted(PageChange.insert(99, "ghost.tbl", 0, 0, new byte[] {1}));

        assertOpenRefused("ghost.tbl");
    }

    @Test
    @DisplayName("a change that does not fit its logged slot: open refuses before writing any page")
    void slotMismatchIsRefusedBeforeAnyWrite() throws IOException {
        crashWithOneRow(); // block 0 of t has a good change waiting, so a one-pass recovery would write it first
        appendCommitted(PageChange.insert(99, "t.tbl", 1, 5, new byte[] {0, 0, 0, 9, 0}));

        assertOpenRefused("t.tbl");
    }

    private void crashWithOneRow() throws IOException {
        QueryEngineImpl engine = engine();
        ok(engine, "CREATE TABLE t (id INTEGER, name VARCHAR(20))");
        ok(engine, "INSERT INTO t (id, name) VALUES (1, 'alice')");
        disk.crash();
    }

    private void appendCommitted(WalRecord change) throws IOException {
        try (WalWriter log = WalWriter.open(RandomAccessFileIO.PROVIDER, db.resolve(WalWriter.FILE_NAME))) {
            log.append(change);
            log.forceUpTo(log.append(new Commit(change.statementId())));
        }
    }

    private void assertOpenRefused(String named) throws IOException {
        File[] files = db.toFile().listFiles();
        List<byte[]> before = new ArrayList<>();
        for (File file : files) {
            before.add(Files.readAllBytes(file.toPath()));
        }

        Exception e = assertThrows(Exception.class, () -> reopened = new QueryEngineImpl(db.toFile()));

        assertTrue(e.getMessage().contains(named), "does not name " + named + ": " + e.getMessage());
        for (int i = 0; i < files.length; i++) {
            assertArrayEquals(before.get(i), Files.readAllBytes(files[i].toPath()), files[i] + " changed");
        }
    }
}
