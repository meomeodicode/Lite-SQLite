package lite.sqlite.server.queryengine;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.TreeMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import lite.sqlite.events.LoggingEventEmitter;
import lite.sqlite.events.api.EventEmitter;
import lite.sqlite.events.model.MutationEvent;
import lite.sqlite.events.model.MutationOperation;
import lite.sqlite.server.storage.io.RandomAccessFileIO;
import lite.sqlite.testing.FaultyIO;
import lite.sqlite.testing.FaultyIO.Point;

/** Slice 4, S4.1, S4.2 and the emitter part of S4.7: one engine, many threads, and after close. */
@DisplayName("Engine lock and close E2E")
class EngineLockE2ETest {

    private static final int THREADS = 4;
    private static final int OPERATIONS = 120;
    private static final int SHARED_IDS = 40;

    @TempDir
    Path tempDir;

    @Test
    @DisplayName("four threads: every success is stored exactly once, no failure is stored, also after reopen")
    void fourThreads() throws Exception {
        Path db = tempDir.resolve("db");
        QueryEngineImpl engine = new QueryEngineImpl(db.toFile());
        ok(engine, "CREATE TABLE t (id INTEGER, who VARCHAR(8))");
        assertNull(engine.doCreateIndex("CREATE UNIQUE INDEX idx ON t (id)").getErrorMessage());
        engine.startTracing(); // so the threads also read the trace while the others write it
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(THREADS);
        List<Future<Map<Integer, String>>> results = new ArrayList<>();
        for (int i = 0; i < THREADS; i++) {
            int thread = i;
            results.add(pool.submit(() -> {
                start.await();
                return mixedWork(engine, thread);
            }));
        }
        start.countDown();

        Map<Integer, String> expected = new TreeMap<>();
        try {
            for (Future<Map<Integer, String>> result : results) {
                for (Map.Entry<Integer, String> row : result.get(120, TimeUnit.SECONDS).entrySet()) {
                    assertNull(expected.put(row.getKey(), row.getValue()), "two inserts of id " + row.getKey() + " succeeded");
                }
            }
        } finally {
            pool.shutdownNow();
        }
        for (int id = 0; id < SHARED_IDS; id++) {
            assertTrue(expected.containsKey(id), "no thread could insert shared id " + id);
        }

        assertRows(engine, expected, "before close");
        engine.close();
        QueryEngineImpl reopened = new QueryEngineImpl(db.toFile());
        assertRows(reopened, expected, "after reopen");
        reopened.close();
    }

    /**
     * Ids from 1000 up belong to one thread, so each of its results is known in advance. Ids below
     * {@link #SHARED_IDS} are tried by every thread and exactly one may win. Returns the rows this thread
     * was told are stored.
     */
    private static Map<Integer, String> mixedWork(QueryEngineImpl engine, int thread) {
        Random random = new Random(thread);
        Map<Integer, String> mine = new LinkedHashMap<>();
        Map<Integer, String> won = new LinkedHashMap<>();
        int nextId = 1000 * (thread + 1);
        int shared = 0;
        for (int i = 0; i < OPERATIONS; i++) {
            List<Integer> ids = new ArrayList<>(mine.keySet());
            int choice = i % 3 == 0 && shared < SHARED_IDS ? 4 : ids.isEmpty() ? 0 : random.nextInt(4);
            String who = String.format("t%d-%04d", thread, i);
            int id = choice == 0 || choice == 4 ? 0 : ids.get(random.nextInt(ids.size()));
            switch (choice) {
                case 0 -> {
                    int fresh = nextId++;
                    ok(engine, "INSERT INTO t (id, who) VALUES (" + fresh + ", '" + who + "')");
                    mine.put(fresh, who);
                }
                case 1 -> {
                    ok(engine, "UPDATE t SET who = '" + who + "' WHERE id = " + id);
                    mine.put(id, who);
                }
                case 2 -> {
                    ok(engine, "DELETE FROM t WHERE id = " + id);
                    mine.remove(id);
                }
                case 3 -> {
                    var result = engine.doQuery("SELECT * FROM t WHERE id = " + id);
                    assertNull(result.getErrorMessage());
                    assertEquals(List.of(List.of(String.valueOf(id), mine.get(id))), result.getRows());
                }
                default -> {
                    int contested = shared++;
                    String error = engine.doUpdate("INSERT INTO t (id, who) VALUES (" + contested + ", '" + who + "')")
                            .getErrorMessage();
                    if (error == null) {
                        won.put(contested, who);
                    } else {
                        assertTrue(error.contains("Duplicate key"), error);
                    }
                }
            }
            assertNotNull(engine.snapshot());
        }
        mine.putAll(won);
        return mine;
    }

    /** The whole table as a list, so a row stored twice shows; then each id again through the index. */
    private static void assertRows(QueryEngineImpl engine, Map<Integer, String> expected, String when) {
        List<String> stored = engine.doQuery("SELECT * FROM t").getRows().stream()
                .map(row -> row.get(0) + "=" + row.get(1)).sorted().toList();
        List<String> wanted = expected.entrySet().stream()
                .map(row -> row.getKey() + "=" + row.getValue()).sorted().toList();
        assertEquals(wanted, stored, when);
        expected.forEach((id, who) -> assertEquals(List.of(List.of(String.valueOf(id), who)),
                engine.doQuery("SELECT * FROM t WHERE id = " + id).getRows(), when + ", index lookup of " + id));
    }

    @Test
    @DisplayName("close racing with writers: every success is there after reopen, every later call says closed")
    void closeRacesWriters() throws Exception {
        Path db = tempDir.resolve("db");
        QueryEngineImpl engine = new QueryEngineImpl(db.toFile());
        ok(engine, "CREATE TABLE t (id INTEGER)");
        CountDownLatch warm = new CountDownLatch(THREADS);
        ExecutorService pool = Executors.newFixedThreadPool(THREADS);
        List<Future<List<Integer>>> results = new ArrayList<>();
        for (int i = 0; i < THREADS; i++) {
            int thread = i;
            results.add(pool.submit(() -> {
                List<Integer> stored = new ArrayList<>();
                try {
                    for (int n = 0; n < 100_000; n++) {
                        int id = thread * 1_000_000 + n;
                        String error = engine.doUpdate("INSERT INTO t (id) VALUES (" + id + ")").getErrorMessage();
                        if (error != null) {
                            assertTrue(error.contains("closed"), error);
                            String later = engine.doQuery("SELECT * FROM t").getErrorMessage();
                            assertTrue(later != null && later.contains("closed"), "after close: " + later);
                            return stored;
                        }
                        stored.add(id);
                        if (stored.size() == 15) {
                            warm.countDown();
                        }
                    }
                    throw new AssertionError("close was never seen");
                } finally {
                    warm.countDown(); // so a failing writer cannot leave the test waiting
                }
            }));
        }

        assertTrue(warm.await(60, TimeUnit.SECONDS));
        engine.close();

        List<String> expected = new ArrayList<>();
        try {
            for (Future<List<Integer>> result : results) {
                result.get(60, TimeUnit.SECONDS).forEach(id -> expected.add(String.valueOf(id)));
            }
        } finally {
            pool.shutdownNow();
        }
        QueryEngineImpl reopened = new QueryEngineImpl(db.toFile());
        List<String> stored = reopened.doQuery("SELECT * FROM t").getRows().stream().map(row -> row.get(0)).toList();
        assertEquals(expected.stream().sorted().toList(), stored.stream().sorted().toList());
        reopened.close();
    }

    @Test
    @DisplayName("after close every entry point fails and no file is opened or changed")
    void afterCloseNothingIsTouched() throws IOException {
        Path db = tempDir.resolve("db");
        FaultyIO io = new FaultyIO(RandomAccessFileIO.PROVIDER);
        Path events = tempDir.resolve("events.ndjson");
        QueryEngineImpl engine = TestEngines.open(db, io, new LoggingEventEmitter(events));
        ok(engine, "CREATE TABLE t (id INTEGER)");
        engine.startTracing();
        engine.close();
        Map<String, byte[]> before = files(db);
        int calls = io.calls().size();

        assertClosed(engine.doQuery("SELECT * FROM t").getErrorMessage());
        assertClosed(engine.doUpdate("INSERT INTO t (id) VALUES (1)").getErrorMessage());
        assertClosed(engine.doUpdate("CREATE TABLE u (id INTEGER)").getErrorMessage());
        assertClosed(engine.doCreateIndex("CREATE INDEX idx ON t (id)").getErrorMessage());
        assertThrows(IllegalStateException.class, engine::startTracing);
        assertThrows(IllegalStateException.class, engine::snapshot);
        assertThrows(IllegalStateException.class, () -> engine.emitUpdateEvents(
                MutationEvent.forMutationResult("t", MutationOperation.INSERT, 1)));
        engine.close();

        assertEquals(calls, io.calls().size(), "file calls after close: " + io.calls());
        assertSameFiles(before, files(db));
        assertTrue(Files.notExists(events), "an event was written after close");
    }

    @Test
    @DisplayName("a closed engine cannot overwrite the catalog of the engine that opened the directory next")
    void closedEngineKeepsTheNextCatalog() {
        Path db = tempDir.resolve("db");
        QueryEngineImpl first = new QueryEngineImpl(db.toFile());
        ok(first, "CREATE TABLE a (id INTEGER)");
        first.close();
        QueryEngineImpl second = new QueryEngineImpl(db.toFile());
        ok(second, "CREATE TABLE b (id INTEGER)");

        assertNotNull(first.doUpdate("CREATE TABLE c (id INTEGER)").getErrorMessage());
        second.close();

        QueryEngineImpl third = new QueryEngineImpl(db.toFile());
        assertNull(third.doQuery("SELECT * FROM a").getErrorMessage());
        assertNull(third.doQuery("SELECT * FROM b").getErrorMessage());
        assertNotNull(third.doQuery("SELECT * FROM c").getErrorMessage());
        third.close();
    }

    @Test
    @DisplayName("an engine whose final flush failed is closed all the same")
    void failedFlushStillCloses() {
        Path db = tempDir.resolve("db");
        FaultyIO io = new FaultyIO(RandomAccessFileIO.PROVIDER);
        ClosingEmitter emitter = new ClosingEmitter(() -> {});
        QueryEngineImpl engine = TestEngines.open(db, io, emitter);
        ok(engine, "CREATE TABLE t (id INTEGER)");
        ok(engine, "INSERT INTO t (id) VALUES (1)");
        io.failOnce("t.tbl", Point.FORCE, new IOException("injected"));

        assertThrows(RuntimeException.class, engine::close);

        assertClosed(engine.doUpdate("INSERT INTO t (id) VALUES (2)").getErrorMessage());
        int calls = io.calls().size();
        assertDoesNotThrow(engine::close);
        assertEquals(calls, io.calls().size(), "the second close did something");
        assertEquals(1, emitter.closes);
        QueryEngineImpl next = new QueryEngineImpl(db.toFile());
        assertEquals(List.of(List.of("1")), next.doQuery("SELECT * FROM t").getRows());
        next.close();
    }

    @Test
    @DisplayName("close closes the emitter once, after the database is unlocked")
    void closesTheEmitterAfterTheLock() {
        Path db = tempDir.resolve("db");
        ClosingEmitter emitter = new ClosingEmitter(() -> new QueryEngineImpl(db.toFile()).close());
        QueryEngineImpl engine = new QueryEngineImpl(db.toFile(), emitter);

        engine.close();
        engine.close();

        assertEquals(1, emitter.closes);
        assertNull(emitter.failure, "the database was still locked while the emitter closed");
    }

    @Test
    @DisplayName("an emitter that fails to close is a warning, not an error")
    void failingEmitterClose() {
        Path db = tempDir.resolve("db");
        ClosingEmitter emitter = new ClosingEmitter(() -> {
            throw new UncheckedIOException(new IOException("broker gone"));
        });
        QueryEngineImpl engine = new QueryEngineImpl(db.toFile(), emitter);

        assertDoesNotThrow(engine::close);

        assertEquals(1, emitter.closes);
    }

    @Test
    @DisplayName("a failed open leaves the emitter to its owner")
    void failedOpenKeepsTheEmitter() {
        Path db = tempDir.resolve("db");
        QueryEngineImpl holder = new QueryEngineImpl(db.toFile());
        ClosingEmitter emitter = new ClosingEmitter(() -> {});

        assertThrows(RuntimeException.class, () -> new QueryEngineImpl(db.toFile(), emitter));

        assertEquals(0, emitter.closes);
        holder.close();
    }

    private static final class ClosingEmitter implements EventEmitter, AutoCloseable {
        private final Runnable onClose;
        int closes;
        Throwable failure;

        ClosingEmitter(Runnable onClose) {
            this.onClose = onClose;
        }

        @Override
        public void emit(MutationEvent event) {
        }

        @Override
        public void close() {
            closes++;
            try {
                onClose.run();
            } catch (RuntimeException e) {
                failure = e;
                throw e;
            }
        }
    }

    private static void ok(QueryEngineImpl engine, String sql) {
        assertNull(engine.doUpdate(sql).getErrorMessage(), sql);
    }

    private static void assertClosed(String error) {
        assertTrue(error != null && error.contains("closed"), "expected a closed-database error: " + error);
    }

    private static Map<String, byte[]> files(Path directory) throws IOException {
        Map<String, byte[]> contents = new TreeMap<>();
        try (Stream<Path> paths = Files.list(directory)) {
            for (Path path : paths.toList()) {
                contents.put(path.getFileName().toString(), Files.readAllBytes(path));
            }
        }
        return contents;
    }

    private static void assertSameFiles(Map<String, byte[]> before, Map<String, byte[]> after) {
        assertEquals(before.keySet(), after.keySet());
        before.forEach((name, bytes) -> assertArrayEquals(bytes, after.get(name), name));
    }
}
