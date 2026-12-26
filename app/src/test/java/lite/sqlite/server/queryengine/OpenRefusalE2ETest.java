package lite.sqlite.server.queryengine;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import lite.sqlite.events.NoOpEventEmitter;
import lite.sqlite.server.catalog.CatalogStore;
import lite.sqlite.server.storage.io.RandomAccessFileIO;
import lite.sqlite.server.wal.WalCodec;
import lite.sqlite.server.wal.WalEntry;
import lite.sqlite.server.wal.WalReader;
import lite.sqlite.server.wal.WalRecord;
import lite.sqlite.server.wal.WalRecord.Commit;
import lite.sqlite.server.wal.WalRecord.PageChange;
import lite.sqlite.server.wal.WalWriter;
import lite.sqlite.testing.SimulatedDisk;

/**
 * US4: damage a crash cannot explain is refused, naming the file and position, and leaves every file
 * byte for byte as it was (FR-012, FR-013, FR-014, FR-019). Damage a crash can explain opens normally.
 */
@DisplayName("Opening a damaged database")
class OpenRefusalE2ETest {

    @TempDir
    Path tempDir;

    private Path db;

    /** Five committed INSERTs that reached only the log: no table page holds them. */
    private List<WalEntry> fiveInsertsOnlyInTheLog() throws IOException {
        db = tempDir.resolve("db");
        SimulatedDisk disk = new SimulatedDisk();
        QueryEngineImpl engine = new QueryEngineImpl(db.toFile(), new NoOpEventEmitter(), new CatalogStore(db, disk), disk);
        ok(engine, "CREATE TABLE t (id INTEGER, name VARCHAR(20))");
        for (int id = 1; id <= 5; id++) {
            ok(engine, "INSERT INTO t (id, name) VALUES (" + id + ", 'row" + id + "')");
        }
        disk.crash();
        return WalReader.parse(Files.readAllBytes(db.resolve("wal.log"))).entries();
    }

    /** Two inserts, then a clean close: every page on disk holds its rows. */
    private void twoRowsClosedCleanly() {
        db = tempDir.resolve("db");
        QueryEngineImpl engine = new QueryEngineImpl(db.toFile());
        ok(engine, "CREATE TABLE t (id INTEGER, name VARCHAR(20))");
        ok(engine, "INSERT INTO t (id, name) VALUES (1, 'alice')");
        ok(engine, "INSERT INTO t (id, name) VALUES (2, 'bob')");
        engine.close();
    }

    /** Flips one byte inside the record of statement {@code id} whose type is {@code type}. */
    private long damage(List<WalEntry> log, Class<? extends WalRecord> type, long statementId) throws IOException {
        long start = 0;
        for (WalEntry entry : log) {
            if (type.isInstance(entry.record()) && entry.record().statementId() == statementId) {
                byte[] bytes = Files.readAllBytes(db.resolve("wal.log"));
                bytes[(int) start + 10] ^= 0x40; // inside the CRC-covered part
                Files.write(db.resolve("wal.log"), bytes);
                return start;
            }
            start = entry.lsn();
        }
        throw new AssertionError("no such record");
    }

    private long statementOf(List<WalEntry> log, int insertNumber) {
        return log.stream().filter(e -> e.record() instanceof Commit).toList().get(insertNumber - 1).record().statementId();
    }

    @Test
    @DisplayName("a damaged record followed by two intact commits: refused, names wal.log and the offset")
    void damageFollowedByTwoCommitsIsRefused() throws IOException {
        List<WalEntry> log = fiveInsertsOnlyInTheLog();
        long offset = damage(log, PageChange.class, statementOf(log, 4)); // then COMMIT 4, INSERT 5, COMMIT 5

        String message = refused();
        assertTrue(message.contains("wal.log") && message.contains("offset " + offset), message);
    }

    @Test
    @DisplayName("damage after a clean close: the refusal names the damaged log, not a page ahead of it")
    void damageAfterCleanCloseNamesTheLog() throws IOException {
        twoRowsClosedCleanly();
        List<WalEntry> log = WalReader.parse(Files.readAllBytes(db.resolve("wal.log"))).entries();
        long offset = damage(log, PageChange.class, log.get(0).record().statementId()); // then COMMIT, INSERT, COMMIT

        String message = refused();
        assertTrue(message.contains("damaged at offset " + offset), message);
    }

    @Test
    @DisplayName("a refusal found at a later page leaves the earlier pages unwritten (D-027)")
    void lateRefusalWritesNoEarlierPage() throws IOException {
        db = tempDir.resolve("db");
        SimulatedDisk disk = new SimulatedDisk();
        QueryEngineImpl engine = new QueryEngineImpl(db.toFile(), new NoOpEventEmitter(), new CatalogStore(db, disk), disk);
        ok(engine, "CREATE TABLE t (id INTEGER, pad VARCHAR(255))");
        for (int id = 1; id <= 25; id++) { // block 0 holds 1 to 19, block 1 the rest
            ok(engine, "INSERT INTO t (id, pad) VALUES (" + id + ", '" + "x".repeat(200) + "')");
        }
        disk.crash(); // block 0 lacks its rows, block 1 was never written
        Path wal = db.resolve("wal.log");
        List<WalEntry> log = WalReader.parse(Files.readAllBytes(wal)).entries();
        long row20 = statementOf(log, 20);
        List<byte[]> kept = new ArrayList<>();
        for (WalEntry entry : log) {
            if (entry.record().statementId() != row20) { // block 1's history now starts at slot 1
                kept.add(WalCodec.encode(entry.record()));
            }
        }
        Files.write(wal, concat(kept));
        byte[] table = Files.readAllBytes(db.resolve("t.tbl"));
        byte[] halfWritten = java.util.Arrays.copyOf(table, 2 * 4096);
        java.util.Arrays.fill(halfWritten, 4096, 4096 + 512, (byte) 7);
        Files.write(db.resolve("t.tbl"), halfWritten);

        String message = refused();
        assertTrue(message.contains("t.tbl block 1"), message);
    }

    @Test
    @DisplayName("a damaged record followed by one intact commit: opens without the unfinished statements")
    void damageFollowedByOneCommitIsCut() throws IOException {
        List<WalEntry> log = fiveInsertsOnlyInTheLog();
        damage(log, Commit.class, statementOf(log, 4)); // then INSERT 5, COMMIT 5

        assertEquals(List.of("1", "2", "3"), ids());
    }

    @Test
    @DisplayName("a damaged last record: opens without it")
    void damagedLastRecordIsCut() throws IOException {
        List<WalEntry> log = fiveInsertsOnlyInTheLog();
        damage(log, Commit.class, statementOf(log, 5));

        assertEquals(List.of("1", "2", "3", "4"), ids());
    }

    @Test
    @DisplayName("P2: wal.log emptied after a clean close: refused, names the page that is ahead")
    void emptiedLogIsRefused() throws IOException {
        twoRowsClosedCleanly();
        Files.write(db.resolve("wal.log"), new byte[0]);

        String message = refused();
        assertTrue(message.contains("t.tbl block 0") && message.contains("ahead"), message);
    }

    @Test
    @DisplayName("a log cut shorter than a page's last change: refused")
    void logShorterThanAPageIsRefused() throws IOException {
        twoRowsClosedCleanly();
        List<WalEntry> log = WalReader.parse(Files.readAllBytes(db.resolve("wal.log"))).entries();
        byte[] bytes = Files.readAllBytes(db.resolve("wal.log"));
        Files.write(db.resolve("wal.log"), java.util.Arrays.copyOf(bytes, (int) log.get(1).lsn()));

        assertTrue(refused().contains("t.tbl block 0"));
    }

    @Test
    @DisplayName("an empty log with a table that never logged a change: opens")
    void emptyLogWithUnloggedTableOpens() throws IOException {
        db = tempDir.resolve("db");
        QueryEngineImpl engine = new QueryEngineImpl(db.toFile());
        ok(engine, "CREATE TABLE t (id INTEGER, name VARCHAR(20))");
        engine.close();
        Files.write(db.resolve("wal.log"), new byte[0]);

        assertEquals(List.of(), ids());
    }

    @Test
    @DisplayName("a half-written page and no history in the log: refused, names the page")
    void halfWrittenPageWithoutHistoryIsRefused() throws IOException {
        twoRowsClosedCleanly();
        Files.write(db.resolve("wal.log"), new byte[0]);
        flipTableByte(4000);

        String message = refused();
        assertTrue(message.contains("t.tbl block 0"), message);
    }

    @Test
    @DisplayName("a half-written page whose history in the log starts after the first row: refused")
    void halfWrittenPageWithPartialHistoryIsRefused() throws IOException {
        twoRowsClosedCleanly();
        Path wal = db.resolve("wal.log");
        List<WalEntry> log = WalReader.parse(Files.readAllBytes(wal)).entries();
        long bob = log.get(log.size() - 1).record().statementId();
        List<byte[]> kept = new ArrayList<>();
        for (WalEntry entry : log) {
            if (entry.record().statementId() == bob) { // the log as if alice was inserted before it existed
                kept.add(WalCodec.encode(entry.record()));
            }
        }
        Files.write(wal, concat(kept));
        flipTableByte(4000);

        String message = refused();
        assertTrue(message.contains("t.tbl block 0"), message);
    }

    @Test
    @DisplayName("a committed change for a table the catalog does not have: refused")
    void unknownTableIsRefused() throws IOException {
        fiveInsertsOnlyInTheLog();
        try (WalWriter log = WalWriter.open(RandomAccessFileIO.PROVIDER, db.resolve("wal.log"))) {
            log.append(PageChange.insert(99, "ghost.tbl", 0, 0, new byte[] {0, 0, 0, 9, 0}));
            log.forceUpTo(log.append(new Commit(99)));
        }

        assertTrue(refused().contains("ghost.tbl"));
    }

    /** Opens, expects a refusal, and checks every file is unchanged and nothing was created. */
    private String refused() throws IOException {
        Map<String, byte[]> before = files();
        RuntimeException e = assertThrows(RuntimeException.class, () -> new QueryEngineImpl(db.toFile()));
        Map<String, byte[]> after = files();
        assertEquals(before.keySet(), after.keySet(), "files created or removed");
        before.forEach((name, bytes) -> assertArrayEquals(bytes, after.get(name), name + " changed"));
        assertTrue(e.getMessage().contains("refusing to start"), e.getMessage());
        return e.getMessage();
    }

    private Map<String, byte[]> files() throws IOException {
        Map<String, byte[]> files = new TreeMap<>();
        try (DirectoryStream<Path> entries = Files.newDirectoryStream(db)) {
            for (Path file : entries) {
                if (!file.getFileName().toString().equals("db.lock")) {
                    files.put(file.getFileName().toString(), Files.readAllBytes(file));
                }
            }
        }
        return files;
    }

    private List<String> ids() {
        QueryEngineImpl engine = new QueryEngineImpl(db.toFile());
        try {
            var result = engine.doQuery("SELECT * FROM t");
            assertNull(result.getErrorMessage());
            return result.getRows().stream().map(row -> row.get(0)).toList();
        } finally {
            engine.close();
        }
    }

    private void flipTableByte(int offset) throws IOException {
        byte[] bytes = Files.readAllBytes(db.resolve("t.tbl"));
        bytes[offset] ^= 0x01;
        Files.write(db.resolve("t.tbl"), bytes);
    }

    private static byte[] concat(List<byte[]> parts) {
        int length = parts.stream().mapToInt(p -> p.length).sum();
        byte[] out = new byte[length];
        int at = 0;
        for (byte[] part : parts) {
            System.arraycopy(part, 0, out, at, part.length);
            at += part.length;
        }
        return out;
    }

    private static void ok(QueryEngineImpl engine, String sql) {
        assertNull(engine.doUpdate(sql).getErrorMessage(), sql);
    }
}
