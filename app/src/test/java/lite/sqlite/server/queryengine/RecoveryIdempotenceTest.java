package lite.sqlite.server.queryengine;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.Closeable;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import lite.sqlite.events.NoOpEventEmitter;
import lite.sqlite.server.catalog.CatalogStore;
import lite.sqlite.server.storage.Page;
import lite.sqlite.server.wal.WalEntry;
import lite.sqlite.server.wal.WalReader;
import lite.sqlite.server.wal.WalRecord.Commit;
import lite.sqlite.testing.SimulatedDisk;
import lite.sqlite.testing.SimulatedDisk.Kind;

/**
 * US2: recovery gives the same result however often it runs or is cut short (FR-003, SC-002). A cut
 * can also leave a half-written page; it is rebuilt from the log (T043, D-023), so every cut gives the
 * same rows.
 */
@DisplayName("Interrupted recovery")
class RecoveryIdempotenceTest {

    private static final int SEEDS = 40;
    private static final String PAD = "x".repeat(200);

    @TempDir
    Path tempDir;

    /** A database after a power loss: old pages, a missing block, a failed statement and a torn log tail. */
    private Path crashed;
    private List<List<String>> expected;
    private int images;
    /** Images already checked, by content: many cuts leave the same bytes, and one check of them is enough. */
    private final Set<List<ByteBuffer>> checked = new HashSet<>();

    @BeforeEach
    void crashADatabase() throws IOException {
        crashed = tempDir.resolve("crashed");
        SimulatedDisk setup = new SimulatedDisk();
        QueryEngineImpl seeded = open(crashed, setup);
        try (Closeable release = setup::crash; Closeable close = seeded::close) {
            ok(seeded, "CREATE TABLE t (id INTEGER, pad VARCHAR(255))");
            assertNull(seeded.doCreateIndex("CREATE UNIQUE INDEX idx_id ON t (id)").getErrorMessage());
            insert(seeded, 1, 45); // about 19 rows per block: three blocks
        }
        SimulatedDisk disk = new SimulatedDisk();
        QueryEngineImpl engine = open(crashed, disk);
        ok(engine, "UPDATE t SET pad = 'short' WHERE id = 3");
        ok(engine, "DELETE FROM t WHERE id = 25");
        assertNotNull(engine.doUpdate("UPDATE t SET id = 77").getErrorMessage(), "precondition: a failed statement");
        insert(engine, 46, 70);
        expected = rows(engine);
        disk.crash();

        Path log = crashed.resolve("wal.log");
        Set<Long> committed = new HashSet<>();
        List<WalEntry> entries = WalReader.parse(Files.readAllBytes(log)).entries();
        entries.stream().filter(e -> e.record() instanceof Commit).forEach(e -> committed.add(e.record().statementId()));
        assertTrue(entries.stream().anyMatch(e -> !committed.contains(e.record().statementId())),
                "precondition: the log holds changes of the failed statement");
        Files.write(log, new byte[] {0, 0, 0, 60, 1, 2, 3}, StandardOpenOption.APPEND);
    }

    @Test
    @DisplayName("recovering twice leaves the same bytes and rows as recovering once")
    void twiceEqualsOnce() throws IOException {
        QueryEngineImpl first = new QueryEngineImpl(crashed.toFile());
        try (Closeable open = first::close) {
            assertEquals(expected, rows(first));
        }
        byte[] table = Files.readAllBytes(crashed.resolve("t.tbl"));
        byte[] log = Files.readAllBytes(crashed.resolve("wal.log"));
        QueryEngineImpl second = new QueryEngineImpl(crashed.toFile());
        try (Closeable open = second::close) {
            assertEquals(expected, rows(second));
        }
        assertArrayEquals(table, Files.readAllBytes(crashed.resolve("t.tbl")));
        assertArrayEquals(log, Files.readAllBytes(crashed.resolve("wal.log")));
    }

    @Test
    @DisplayName("a power cut at any disk operation of recovery, then a second recovery, gives the same rows")
    void cutAtEveryOperation() throws IOException {
        byte[] before = Files.readAllBytes(crashed.resolve("t.tbl"));
        SimulatedDisk disk = new SimulatedDisk();
        Set<Kind> kinds = new HashSet<>();
        int[] seen = new int[2]; // whole-page images with part of the pages recovered; images with a torn page
        disk.beforeEachOperation(operation -> {
            kinds.add(operation.kind());
            checkImages(disk, "before operation " + operation.number() + " " + operation.kind(), before, seen);
        });
        open(crashed, disk);
        disk.beforeEachOperation(operation -> {});
        checkImages(disk, "after recovery", before, seen); // the recovered pages are not forced
        disk.crash();

        assertEquals(Set.of(Kind.TRUNCATE, Kind.FORCE, Kind.WRITE), kinds, "recovery's operations");
        assertTrue(seen[0] > 0, "precondition: some cuts left a partly recovered table");
        assertTrue(seen[1] > 0, "precondition: some cuts left a half-written page");
    }

    private void checkImages(SimulatedDisk disk, String when, byte[] before, int[] seen) throws IOException {
        for (int seed = 0; seed < SEEDS; seed++) {
            Path image = tempDir.resolve("image-" + images++);
            disk.imageAfterPowerLoss(seed, image);
            if (hasTornPage(image)) {
                seen[1]++;
            } else if (!Arrays.equals(before, Files.readAllBytes(image.resolve("t.tbl")))) {
                seen[0]++;
            }
            sameRows(image, when + ", seed " + seed);
        }
    }

    @Test
    @DisplayName("five power cuts in a row, each during recovery from the previous one, lose nothing")
    void cutAgainAndAgain() throws IOException {
        int fullChains = 0;
        for (int seed = 0; seed < SEEDS; seed++) {
            Path current = copy(crashed);
            int cuts = 0;
            while (cuts < 5) {
                SimulatedDisk disk = new SimulatedDisk();
                Path next = tempDir.resolve("image-" + images++);
                long cutAt = 1 + (seed + 3L * cuts) % 7;
                int outcome = 100 * seed + cuts;
                disk.beforeEachOperation(operation -> {
                    if (operation.number() == cutAt) {
                        disk.imageAfterPowerLoss(outcome, next);
                        disk.crash();
                    }
                });
                try {
                    open(current, disk);
                    disk.imageAfterPowerLoss(outcome, next); // recovery had fewer operations left than cutAt
                    disk.crash();
                } catch (RuntimeException powerWentOut) {
                    assertTrue(Files.exists(next), () -> "open failed before the cut: " + powerWentOut);
                }
                current = next;
                cuts++;
            }
            fullChains += cuts == 5 ? 1 : 0;
            sameRows(current, "chain " + seed);
        }
        assertEquals(SEEDS, fullChains);
    }

    private void sameRows(Path image, String when) throws IOException {
        if (!checked.add(List.of(ByteBuffer.wrap(Files.readAllBytes(image.resolve("t.tbl"))),
                ByteBuffer.wrap(Files.readAllBytes(image.resolve("wal.log")))))) {
            return;
        }
        SimulatedDisk disk = new SimulatedDisk(); // no real fsyncs: hundreds of images are opened
        QueryEngineImpl engine;
        try {
            engine = open(image, disk);
        } catch (RuntimeException e) {
            throw new AssertionError(when + ": " + e.getMessage(), e);
        }
        try (Closeable release = disk::crash) {
            assertEquals(expected, rows(engine), when);
            assertNotNull(engine.doUpdate("INSERT INTO t (id, pad) VALUES (70, 'again')").getErrorMessage(),
                    when + ": the index knows every row");
        }
    }

    /** Prediction P7: until T043 a half-written page failed SELECT, or refused the open with an index. */
    @Test
    @DisplayName("P7: a half-written page is rebuilt, with or without an index")
    void halfWrittenPageIsRebuilt() throws IOException {
        for (boolean indexed : new boolean[] {false, true}) {
            Path db = tempDir.resolve("p7-" + indexed);
            SimulatedDisk disk = new SimulatedDisk();
            QueryEngineImpl engine = open(db, disk);
            ok(engine, "CREATE TABLE t (id INTEGER, pad VARCHAR(255))");
            if (indexed) {
                assertNull(engine.doCreateIndex("CREATE UNIQUE INDEX idx_id ON t (id)").getErrorMessage());
            }
            insert(engine, 1, 10);
            disk.crash();

            SimulatedDisk second = new SimulatedDisk();
            open(db, second);
            Path torn = null;
            for (int seed = 0; torn == null; seed++) {
                assertTrue(seed < 200, "recovery wrote no page that could tear"); // else a broken redo loops forever
                Path image = tempDir.resolve("image-" + images++);
                second.imageAfterPowerLoss(seed, image);
                torn = hasTornPage(image) ? image : null;
            }
            second.crash();

            QueryEngineImpl after = new QueryEngineImpl(torn.toFile());
            try {
                assertEquals(10, rows(after).size(), "indexed: " + indexed);
            } finally {
                after.close();
            }
        }
    }

    private static QueryEngineImpl open(Path db, SimulatedDisk disk) {
        return new QueryEngineImpl(db.toFile(), new NoOpEventEmitter(), new CatalogStore(db, disk), disk);
    }

    private static boolean hasTornPage(Path db) throws IOException {
        byte[] table = Files.readAllBytes(db.resolve("t.tbl"));
        for (int at = 0; at < table.length; at += Page.PAGE_SIZE) {
            if (!new Page(Arrays.copyOfRange(table, at, at + Page.PAGE_SIZE)).verifyChecksum()) {
                return true;
            }
        }
        return false;
    }

    private Path copy(Path source) throws IOException {
        Path target = Files.createDirectory(tempDir.resolve("image-" + images++));
        try (DirectoryStream<Path> files = Files.newDirectoryStream(source)) {
            for (Path file : files) {
                Files.copy(file, target.resolve(file.getFileName()));
            }
        }
        return target;
    }

    private static void insert(QueryEngineImpl engine, int from, int to) {
        for (int id = from; id <= to; id++) {
            ok(engine, "INSERT INTO t (id, pad) VALUES (" + id + ", '" + PAD + "')");
        }
    }

    private static void ok(QueryEngineImpl engine, String sql) {
        assertNull(engine.doUpdate(sql).getErrorMessage(), sql);
    }

    private static List<List<String>> rows(QueryEngineImpl engine) {
        var result = engine.doQuery("SELECT * FROM t");
        assertNull(result.getErrorMessage());
        assertFalse(result.getRows().isEmpty());
        return result.getRows();
    }
}
