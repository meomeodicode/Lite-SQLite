package lite.sqlite.server.queryengine;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.io.File;
import java.io.IOException;
import java.nio.file.Path;
import java.util.List;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import lite.sqlite.events.NoOpEventEmitter;
import lite.sqlite.server.catalog.CatalogStore;
import lite.sqlite.server.storage.io.FileIO;
import lite.sqlite.server.storage.io.RandomAccessFileIO;
import lite.sqlite.server.wal.WalEntry;
import lite.sqlite.server.wal.WalReader;
import lite.sqlite.server.wal.WalRecord;
import lite.sqlite.server.wal.WalRecord.Commit;
import lite.sqlite.testing.RecordingIO;
import lite.sqlite.testing.RecordingIO.Op;
import lite.sqlite.testing.SimulatedDisk;

/**
 * US1: a write statement reports success only after its COMMIT record is durable, with exactly one
 * WAL fsync (FR-002, FR-003, SC-001, SC-002). A failed WAL fsync fails the statement and leaves the
 * table as it was (D-020).
 */
@DisplayName("Commit point E2E")
class CommitPointE2ETest {

    @TempDir
    Path tempDir;

    private File dbDirectory;
    private SimulatedDisk disk;
    private RecordingIO io;
    private QueryEngineImpl reopened;

    @BeforeEach
    void setUp() {
        dbDirectory = tempDir.resolve("database").toFile();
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
        return new QueryEngineImpl(dbDirectory, new NoOpEventEmitter(), new CatalogStore(dbDirectory.toPath(), io), io);
    }

    private static void ok(QueryEngineImpl engine, String sql) {
        assertNull(engine.doUpdate(sql).getErrorMessage(), sql);
    }

    private List<WalEntry> durableLog() throws IOException {
        try (FileIO wal = RandomAccessFileIO.PROVIDER.open(dbDirectory.toPath().resolve("wal.log"))) {
            return WalReader.readAll(wal);
        }
    }

    private QueryEngineImpl powerLossAndReopen() throws IOException {
        disk.crash();
        reopened = new QueryEngineImpl(dbDirectory);
        return reopened;
    }

    @Test
    @DisplayName("INSERT, UPDATE, DELETE: success means a durable COMMIT, after exactly one WAL fsync each")
    void eachWriteForcesWalExactlyOnce() throws IOException {
        QueryEngineImpl engine = engine();
        ok(engine, "CREATE TABLE t (id INTEGER, name VARCHAR(20))");

        for (String sql : List.of(
                "INSERT INTO t (id, name) VALUES (1, 'alice')",
                "UPDATE t SET name = 'al' WHERE id = 1",
                "DELETE FROM t WHERE id = 1")) {
            io.clear();
            ok(engine, sql);

            assertEquals(1, io.count("wal.log", Op.FORCE), "WAL fsyncs during: " + sql);
            List<WalEntry> log = durableLog();
            WalRecord last = log.get(log.size() - 1).record();
            assertInstanceOf(Commit.class, last, "the durable log must end in this statement's COMMIT: " + sql);
            long changes = log.stream()
                    .filter(e -> e.record() instanceof WalRecord.PageChange
                            && e.record().statementId() == last.statementId())
                    .count();
            assertEquals(1, changes, "one page change logged before the COMMIT: " + sql);
        }
    }

    @Test
    @DisplayName("INSERT into a block with room: one log fsync, and no table page is written or forced")
    void insertWritesNoTablePage() {
        QueryEngineImpl engine = engine();
        ok(engine, "CREATE TABLE t (id INTEGER, name VARCHAR(20))");
        io.clear();

        ok(engine, "INSERT INTO t (id, name) VALUES (1, 'alice')");

        assertEquals(1, io.count("wal.log", Op.FORCE), "log fsyncs");
        assertEquals(List.of(), io.calls().stream().filter(c -> c.file().endsWith(".tbl")).toList());
    }

    @Test
    @DisplayName("WAL fsync fails: INSERT errors, and after a power loss the row and its COMMIT are absent")
    void walForceFailureFailsInsert() throws IOException {
        QueryEngineImpl engine = engine();
        ok(engine, "CREATE TABLE t (id INTEGER, name VARCHAR(20))");
        ok(engine, "INSERT INTO t (id, name) VALUES (1, 'alice')");

        io.failForceOf("wal.log");
        assertNotNull(engine.doUpdate("INSERT INTO t (id, name) VALUES (2, 'bob')").getErrorMessage(),
                "the INSERT reported success although its COMMIT never became durable");
        assertEquals(List.of(List.of("1", "alice")), engine.doQuery("SELECT * FROM t").getRows(),
                "the failed INSERT is still visible in memory");

        QueryEngineImpl after = powerLossAndReopen();

        assertEquals(List.of(List.of("1", "alice")), after.doQuery("SELECT * FROM t").getRows());
        assertEquals(1, durableLog().stream().filter(e -> e.record() instanceof Commit).count(),
                "only the first INSERT may have a durable COMMIT");
    }

    @Test
    @DisplayName("WAL fsync fails: UPDATE and DELETE error and change nothing, in memory or on disk")
    void walForceFailureFailsUpdateAndDelete() throws IOException {
        QueryEngineImpl engine = engine();
        ok(engine, "CREATE TABLE t (id INTEGER, name VARCHAR(20))");
        ok(engine, "INSERT INTO t (id, name) VALUES (1, 'alice')");
        ok(engine, "INSERT INTO t (id, name) VALUES (2, 'bob')");
        List<List<String>> before = List.of(List.of("1", "alice"), List.of("2", "bob"));

        io.failForceOf("wal.log");
        assertNotNull(engine.doUpdate("UPDATE t SET name = 'zed'").getErrorMessage(), "UPDATE");
        assertEquals(before, engine.doQuery("SELECT * FROM t").getRows(), "after the failed UPDATE");
        assertNotNull(engine.doUpdate("DELETE FROM t WHERE id = 1").getErrorMessage(), "DELETE");
        assertEquals(before, engine.doQuery("SELECT * FROM t").getRows(), "after the failed DELETE");

        assertEquals(before, powerLossAndReopen().doQuery("SELECT * FROM t").getRows());
    }
}
