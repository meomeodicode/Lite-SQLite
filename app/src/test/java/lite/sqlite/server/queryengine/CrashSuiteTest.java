package lite.sqlite.server.queryengine;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.OutputStream;
import java.io.PrintStream;
import java.nio.ByteBuffer;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.SplittableRandom;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicLong;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import lite.sqlite.cli.TableDto;
import lite.sqlite.events.NoOpEventEmitter;
import lite.sqlite.server.catalog.CatalogStore;
import lite.sqlite.server.storage.Page;
import lite.sqlite.server.storage.index.TableIndex;
import lite.sqlite.server.storage.io.FileIO;
import lite.sqlite.server.storage.table.RecordId;
import lite.sqlite.server.storage.table.Table;
import lite.sqlite.testing.CrashWorkload;
import lite.sqlite.testing.CrashWorkload.Expect;
import lite.sqlite.testing.CrashWorkload.Statement;
import lite.sqlite.testing.SimulatedDisk;
import lite.sqlite.testing.SimulatedDisk.Kind;

/**
 * FR-016, SC-001, SC-002: seeded workloads with the power cut before every disk operation. Each time,
 * one possible outcome is opened and checked (spec "Invariants"):
 * <ul>
 *   <li>I1, I2: the rows equal the model after the last acknowledged statement, or after the running one.
 *   <li>I3: every page passes its checksum.
 *   <li>I4: each index finds exactly the rows a full scan finds.
 *   <li>I5: for about one crash point in four, a second cut during or just after recovery gives the same rows.
 * </ul>
 * Even seeds start with a table larger than the buffer pool, so pages are evicted in the middle of the
 * workload; odd seeds start empty, so the file grows. A failure names the seed and the operation.
 */
@DisplayName("Crash suite")
class CrashSuiteTest {

    private static final int STATEMENTS = 40;
    private static final int LOADED_ROWS = 116; // two rows a page: more pages than the 50-frame pool
    private static final int THREADS = Math.max(2, Math.min(8, Runtime.getRuntime().availableProcessors() / 2));

    @TempDir
    Path tempDir;

    private final AtomicLong crashPoints = new AtomicLong();
    private final AtomicLong runningPresent = new AtomicLong();
    private final AtomicLong runningAbsent = new AtomicLong();
    private final AtomicLong evictions = new AtomicLong();
    private final AtomicLong secondCuts = new AtomicLong();
    private final AtomicLong tornReplayImages = new AtomicLong();
    private final AtomicLong partialReplayImages = new AtomicLong();
    private final AtomicLong retriesAccepted = new AtomicLong();
    private final AtomicLong retriesRejected = new AtomicLong();
    private final AtomicLong failedStatements = new AtomicLong();

    @Test
    @DisplayName("no acknowledged statement is lost and none is half visible, at any crash point")
    void everyCrashPointKeepsTheInvariants() throws Exception {
        int seeds = Integer.getInteger("crash.seeds", 10);
        PrintStream console = System.err;
        System.setErr(new PrintStream(OutputStream.nullOutputStream())); // the engine prints every failed statement
        ExecutorService pool = Executors.newFixedThreadPool(THREADS);
        List<String> failures = new ArrayList<>();
        try {
            List<Future<?>> runs = new ArrayList<>();
            for (int i = 0; i < seeds; i++) {
                long seed = i;
                runs.add(pool.submit(() -> {
                    new Run(seed).execute();
                    return null;
                }));
            }
            for (Future<?> run : runs) {
                try {
                    run.get();
                } catch (java.util.concurrent.ExecutionException e) {
                    failures.add(String.valueOf(e.getCause().getMessage()));
                }
            }
        } finally {
            pool.shutdownNow();
            System.setErr(console);
        }
        System.out.printf("crash suite: %d seeds, %d crash points, running statement present %d / absent %d, %d evictions, "
                + "%d recovery cuts (%d with torn replay pages, %d with partly replayed tables), "
                + "retried INSERT accepted %d / duplicate %d, %d failed statements%n",
                seeds, crashPoints.get(), runningPresent.get(), runningAbsent.get(), evictions.get(), secondCuts.get(),
                tornReplayImages.get(), partialReplayImages.get(), retriesAccepted.get(), retriesRejected.get(),
                failedStatements.get());
        assertTrue(failures.isEmpty(), () -> failures.size() + " of " + seeds + " seeds failed:\n" + String.join("\n", failures));

        // Without these the suite could pass by never reaching the interesting cases.
        assertTrue(runningPresent.get() > 0 && runningAbsent.get() > 0, "P1: an unacknowledged statement may be there or not");
        assertTrue(evictions.get() > 0, "pages were written in the middle of a workload");
        assertTrue(tornReplayImages.get() > 0, "I5: a second cut must leave a newly torn replay page");
        assertTrue(partialReplayImages.get() > 0, "I5: a second cut must preserve some replayed pages and lose others");
        assertTrue(retriesAccepted.get() > 0 && retriesRejected.get() > 0, "P11: a retry succeeds or is a duplicate");
        assertTrue(failedStatements.get() > 0, "some statements failed");
    }

    /** One seed: one workload, one crash image per disk operation. */
    private final class Run {
        private final long seed;
        private final Path directory;
        private final SimulatedDisk disk = new SimulatedDisk();
        private CrashWorkload workload;
        private List<List<String>> acknowledged;
        /** The running statement; null between statements and during close. */
        private Statement running;
        private boolean sawRunningPresent;

        Run(long seed) {
            this.seed = seed;
            this.directory = tempDir.resolve("seed-" + seed);
        }

        void execute() throws Exception {
            workload = new CrashWorkload(seed);
            QueryEngineImpl engine = open(directory, disk);
            assertNull(engine.doUpdate(CrashWorkload.createTable()).getErrorMessage());
            for (String index : CrashWorkload.createIndexes()) {
                assertNull(engine.doCreateIndex(index).getErrorMessage());
            }
            if (seed % 2 == 0) {
                for (int i = 0; i < LOADED_ROWS; i++) {
                    assertNull(engine.doUpdate(workload.load().sql()).getErrorMessage());
                    workload.confirm();
                }
            }
            acknowledged = workload.rows();

            disk.beforeEachOperation(this::cutPower);
            for (int i = 0; i < STATEMENTS; i++) {
                Statement statement = workload.next();
                running = statement;
                sawRunningPresent = false;
                String error = engine.doUpdate(statement.sql()).getErrorMessage();
                checkReply(statement, error);
                if (error == null) {
                    workload.confirm();
                } else {
                    failedStatements.incrementAndGet();
                }
                running = null;
                acknowledged = workload.rows();
                String where = "seed " + seed + ", no crash, after " + brief(statement);
                assertRowsEqual(acknowledged, rows(engine, "SELECT * FROM t"), where);
                try {
                    checkIndexes(engine, acknowledged); // here too: opening rebuilds the indexes and would hide a stale one
                } catch (AssertionError e) {
                    throw new AssertionError(where + ": " + e.getMessage(), e);
                }
            }
            engine.close();
            disk.beforeEachOperation(operation -> {});
            disk.crash();
        }

        private void checkReply(Statement statement, String error) {
            String where = "seed " + seed + ": " + brief(statement) + " -> " + error;
            if (statement.expect() == Expect.DUPLICATE) {
                assertTrue(error != null && error.contains("Duplicate key"), where);
            } else if (statement.expect() == Expect.OK) {
                assertNull(error, where);
            } else {
                assertTrue(error == null || error.contains("Unable to update record"), where);
            }
            assertTrue(error == null || !sawRunningPresent, where + ": a failed statement was visible after a crash");
        }

        private void cutPower(SimulatedDisk.Operation operation) throws IOException {
            crashPoints.incrementAndGet();
            if (running != null && !running.insertsNewRow() && operation.kind() == Kind.WRITE
                    && operation.file().endsWith("t.tbl")) {
                evictions.incrementAndGet(); // UPDATE and DELETE add no block, so this is a page leaving the pool
            }
            Path image = directory.resolveSibling("image-" + seed + "-" + operation.number());
            long outcome = seed * 1_000_003 + operation.number();
            String where = "seed " + seed + ", operation " + operation.number() + " (" + operation.kind() + " "
                    + operation.file().getFileName() + ") during " + (running == null ? "close or SELECT" : brief(running));
            try {
                disk.imageAfterPowerLoss(outcome, image);
                List<List<String>> recovered = check(image);
                // Sampling a second cut must not select the first image's write-survival mode.
                SplittableRandom recoveryRandom = new SplittableRandom(~outcome);
                if (recoveryRandom.nextInt(4) == 0) {
                    cutDuringRecovery(image, outcome, recovered, recoveryRandom);
                }
                delete(image);
            } catch (AssertionError | RuntimeException e) {
                throw new CrashFailure(where + ": " + e.getMessage(), e);
            }
        }

        /** Opens what survived, checks I1 to I4 and returns the rows. Changes {@code image}: recovery and the retry force. */
        private List<List<String>> check(Path image) throws IOException {
            SimulatedDisk after = new SimulatedDisk();
            QueryEngineImpl engine = open(image, after);
            try {
                List<List<String>> found = rows(engine, "SELECT * FROM t");
                boolean present = running != null && found.equals(running.after());
                if (!found.equals(acknowledged) && !present) {
                    throw new AssertionError("I1/I2: found " + CrashWorkload.brief(found) + "\n  acknowledged "
                            + CrashWorkload.brief(acknowledged)
                            + (running == null ? "" : "\n  or with the running statement " + CrashWorkload.brief(running.after())));
                }
                if (running != null && !running.after().equals(acknowledged)) {
                    (present ? runningPresent : runningAbsent).incrementAndGet();
                    sawRunningPresent |= present;
                }
                checkPages(image, after);
                checkIndexes(engine, found);
                if (running != null && running.insertsNewRow()) {
                    retry(engine, present);
                }
                return found;
            } finally {
                after.crash();
            }
        }

        /** Prediction P11: the client heard nothing and sends the INSERT again. */
        private void retry(QueryEngineImpl engine, boolean present) {
            String error = engine.doUpdate(running.sql()).getErrorMessage();
            if (present) {
                assertTrue(error != null && error.contains("Duplicate key"), "P11: the row was there, but the retry gave " + error);
                retriesRejected.incrementAndGet();
            } else {
                assertNull(error, "P11: the row was not there, but the retry failed");
                retriesAccepted.incrementAndGet();
            }
            assertRowsEqual(running.after(), rows(engine, "SELECT * FROM t"),
                    "P11: rows after the retry");
        }

        /** I3, on the bytes the engine would read: the page cache over the durable file. */
        private void checkPages(Path image, SimulatedDisk after) throws IOException {
            byte[] table = readTable(image, after);
            for (int at = 0; at < table.length; at += Page.PAGE_SIZE) {
                assertTrue(new Page(pageBytes(table, at)).verifyChecksum(),
                        "I3: block " + at / Page.PAGE_SIZE + " fails its checksum");
            }
        }

        /**
         * I4. One WHERE per crash point goes through SQL; the other lookups go to the indexes directly,
         * because parsing SQL for each took most of the run time.
         */
        private void checkIndexes(QueryEngineImpl engine, List<List<String>> scanned) throws IOException {
            String someGroup = String.valueOf(scanned.size() % CrashWorkload.GROUPS);
            assertEquals(scanned.stream().filter(row -> row.get(1).equals(someGroup)).toList(),
                    rows(engine, "SELECT * FROM t WHERE grp = " + someGroup), "I4: idx_grp through SQL, group " + someGroup);

            Table table = engine.tableForTest("t");
            for (int group = 0; group < CrashWorkload.GROUPS; group++) {
                String value = String.valueOf(group);
                assertEquals(scanned.stream().filter(row -> row.get(1).equals(value)).map(row -> row.get(0)).toList(),
                        idsAt(table, index(table, "grp").searchAll(group)), "I4: idx_grp, group " + group);
            }
            List<String> ids = scanned.stream().map(row -> row.get(0)).toList();
            for (int id = 1; id <= LOADED_ROWS + 2 * STATEMENTS; id++) { // every id that is or was there
                RecordId location = index(table, "id").search(id);
                String value = String.valueOf(id);
                assertEquals(ids.contains(value) ? List.of(value) : List.of(),
                        idsAt(table, location == null ? List.of() : List.of(location)), "I4: idx_id, id " + id);
            }
        }

        @SuppressWarnings("unchecked")
        private TableIndex<Integer> index(Table table, String column) {
            return (TableIndex<Integer>) table.findIndexForColumn(column);
        }

        private List<String> idsAt(Table table, List<RecordId> locations) throws IOException {
            List<String> ids = new ArrayList<>();
            for (RecordId location : locations) {
                ids.add(String.valueOf(table.getRecord(location).getValues()[0]));
            }
            ids.sort(Comparator.comparingInt(Integer::parseInt));
            return ids;
        }

        /** I5 and SC-002: cut at a random recovery boundary, then recover the resulting image. */
        private void cutDuringRecovery(Path image, long outcome, List<List<String>> recovered,
                SplittableRandom recoveryRandom) throws IOException {
            Path first = image.resolveSibling(image.getFileName() + "-first"); // fresh: check() changed its image
            disk.imageAfterPowerLoss(outcome, first);
            byte[] before = Files.readAllBytes(first.resolve("t.tbl"));
            SimulatedDisk counting = new SimulatedDisk();
            long operations;
            byte[] fullyReplayed;
            try {
                open(first, counting);
                operations = counting.operationCount();
                fullyReplayed = readTable(first, counting);
            } finally {
                counting.crash();
            }
            delete(first);
            if (operations == 0) {
                return; // nothing to cut
            }

            disk.imageAfterPowerLoss(outcome, first);
            long cutAfter = recoveryRandom.nextLong(operations + 1);
            long secondOutcome = recoveryRandom.nextLong();
            Path second = image.resolveSibling(image.getFileName() + "-second");
            SimulatedDisk cut = new SimulatedDisk();
            cut.beforeEachOperation(operation -> {
                if (operation.number() - 1 == cutAfter) {
                    cut.imageAfterPowerLoss(secondOutcome, second);
                }
            });
            try {
                open(first, cut);
                if (cutAfter == operations) {
                    // Recovery leaves its last page write unforced, so it can still tear here.
                    cut.imageAfterPowerLoss(secondOutcome, second);
                }
            } finally {
                cut.crash();
            }
            byte[] interrupted = Files.readAllBytes(second.resolve("t.tbl"));
            assertRowsEqual(recovered, check(second), "I5: second cut after " + cutAfter + " of " + operations
                    + " recovery operations");
            secondCuts.incrementAndGet();
            recordReplayCoverage(before, fullyReplayed, interrupted);
            delete(first);
            delete(second);
        }
    }

    private void recordReplayCoverage(byte[] before, byte[] fullyReplayed, byte[] interrupted) {
        if (Arrays.equals(before, interrupted) || Arrays.equals(fullyReplayed, interrupted)) {
            return;
        }
        boolean keptReplay = false;
        boolean lostReplay = false;
        boolean tornReplay = false;
        for (int at = 0; at < fullyReplayed.length; at += Page.PAGE_SIZE) {
            byte[] oldPage = pageBytes(before, at);
            byte[] replayedPage = pageBytes(fullyReplayed, at);
            byte[] interruptedPage = pageBytes(interrupted, at);
            if (Arrays.equals(interruptedPage, oldPage)) {
                lostReplay |= !Arrays.equals(replayedPage, oldPage);
            } else if (Arrays.equals(interruptedPage, replayedPage)) {
                keptReplay = true;
            } else if (!new Page(interruptedPage).verifyChecksum()) {
                tornReplay = true;
            }
        }
        if (keptReplay && lostReplay) {
            partialReplayImages.incrementAndGet();
        }
        if (tornReplay) {
            tornReplayImages.incrementAndGet();
        }
    }

    private static byte[] readTable(Path image, SimulatedDisk disk) throws IOException {
        try (FileIO file = disk.open(image.resolve("t.tbl"))) {
            byte[] table = new byte[(int) file.size()];
            file.read(0, ByteBuffer.wrap(table));
            return table;
        }
    }

    /** As in the engine, bytes past the end of the file read as zero. */
    private static byte[] pageBytes(byte[] table, int offset) {
        int start = Math.min(offset, table.length);
        return Arrays.copyOfRange(table, start, start + Page.PAGE_SIZE);
    }

    private static void assertRowsEqual(List<List<String>> expected, List<List<String>> found, String where) {
        assertTrue(expected.equals(found), () -> {
            String expectedBrief = CrashWorkload.brief(expected);
            String foundBrief = CrashWorkload.brief(found);
            if (expectedBrief.equals(foundBrief)) {
                return where + "\n  expected " + expected + "\n  found " + found;
            }
            return where + "\n  expected " + expectedBrief + "\n  found " + foundBrief;
        });
    }

    /** An Error, so that the engine's catch blocks do not turn it into a failed statement. */
    private static final class CrashFailure extends AssertionError {
        CrashFailure(String message, Throwable cause) {
            super(message, cause);
        }
    }

    private static String brief(Statement statement) {
        return statement.sql().replaceAll("([a-z])\\1{4,}", "$1..");
    }

    private static QueryEngineImpl open(Path db, SimulatedDisk disk) {
        return new QueryEngineImpl(db.toFile(), new NoOpEventEmitter(), new CatalogStore(db, disk), disk);
    }

    private static List<List<String>> rows(QueryEngineImpl engine, String sql) {
        TableDto result = engine.doQuery(sql);
        assertNull(result.getErrorMessage(), sql);
        assertNotNull(result.getRows());
        return result.getRows().stream().sorted(Comparator.comparingInt(row -> Integer.parseInt(row.get(0)))).toList();
    }

    private static void delete(Path image) throws IOException {
        try (DirectoryStream<Path> files = Files.newDirectoryStream(image)) {
            for (Path file : files) {
                Files.delete(file);
            }
        }
        Files.delete(image);
    }
}
