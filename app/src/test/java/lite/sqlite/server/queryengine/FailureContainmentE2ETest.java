package lite.sqlite.server.queryengine;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import lite.sqlite.cli.SqlInput;
import lite.sqlite.server.storage.index.TableIndex;
import lite.sqlite.server.storage.io.RandomAccessFileIO;
import lite.sqlite.server.wal.WalRecord.Commit;
import lite.sqlite.server.wal.WalRecord.PageChange;
import lite.sqlite.testing.FaultyIO;
import lite.sqlite.testing.FaultyIO.Point;

/** Slice 4, S4.4 and S4.6 to S4.8: what a failed statement reports and what it leaves behind. */
@DisplayName("Failure containment E2E")
class FailureContainmentE2ETest {

    private static final List<String> BEFORE = List.of("1|a", "2|b");

    @TempDir
    Path tempDir;

    private final FaultyIO io = new FaultyIO(RandomAccessFileIO.PROVIDER);
    private QueryEngineImpl engine;
    private Path db;

    @AfterEach
    void tearDown() {
        io.heal();
        if (engine != null) {
            engine.close();
        }
    }

    /** A write statement and the rows it would leave. */
    private record Write(String sql, List<String> after) {}

    private static final List<Write> WRITES = List.of(
            new Write("INSERT INTO t (id, name) VALUES (3, 'c')", List.of("1|a", "2|b", "3|c")),
            new Write("UPDATE t SET name = 'z'", List.of("1|z", "2|z")),
            new Write("DELETE FROM t WHERE id = 2", List.of("1|a")));

    @Test
    @DisplayName("fsync fails at commit: the outcome is unknown, and the statement appears after a reopen")
    void fsyncFailureAtCommit() {
        for (Write write : WRITES) {
            open(write.sql().substring(0, 6));
            io.failOnce("wal.log", Point.FORCE, new IOException("injected fsync failure"));

            assertOutcomeUnknown(run(write.sql()));

            assertRows(BEFORE, "after the failure: " + write.sql());
            assertLogStopped();
            reopen();
            assertRows(write.after(), "after reopen: " + write.sql());
            engine.close();
        }
        engine = null;
    }

    @Test
    @DisplayName("write fails at commit: the outcome is reported unknown, and here the statement does not appear")
    void writeFailureAtCommit() {
        for (Write write : WRITES) {
            open(write.sql().substring(0, 6));
            io.failOnce("wal.log", Point.WRITE, new IOException("injected write failure"));

            assertOutcomeUnknown(run(write.sql()));

            assertRows(BEFORE, "after the failure: " + write.sql());
            assertLogStopped();
            reopen();
            assertRows(BEFORE, "after reopen: " + write.sql());
            engine.close();
        }
        engine = null;
    }

    @Test
    @DisplayName("a full log fails before the commit record, so the outcome is not unknown")
    void logFullIsAnOrdinaryFailure() {
        open("full");
        engine.setLogSizeLimitForTest(1);

        String error = run(WRITES.get(0).sql());

        assertTrue(error.contains("log is full"), error);
        assertTrue(!error.contains("unknown"), error);
        assertTrue(!error.contains("-Xmx"), "the heap did not set this limit: " + error);
    }

    @Test
    @DisplayName("an Error writing the log stops it: a later fsync cannot make the aborted statement durable")
    void errorWritingTheLogCannotBecomeDurableLater() {
        open("oom-write");
        Error injected = new Error("injected");
        io.failOnce("wal.log", Point.WRITE, injected);

        assertSame(injected, assertThrows(Error.class, () -> run(WRITES.get(0).sql())));
        String next = run("INSERT INTO t (id, name) VALUES (4, 'd')");

        assertNotNull(next, "the log still accepted writes, with the aborted COMMIT in its buffer");
        assertRows(BEFORE, "after the failure");
        reopen();
        assertRows(BEFORE, "after reopen");
    }

    @Test
    @DisplayName("an Error at the commit fsync aborts in memory and says the outcome is unknown")
    void errorAtTheCommitFsync() {
        open("oom-force");
        Error injected = new Error("injected");
        io.failOnce("wal.log", Point.FORCE, injected);

        Error thrown = assertThrows(Error.class, () -> run(WRITES.get(0).sql()));

        assertSame(injected, thrown);
        String note = Arrays.stream(thrown.getSuppressed()).map(Throwable::getMessage).collect(Collectors.joining());
        assertOutcomeUnknown(note);
        assertRows(BEFORE, "after the failure");
        assertLogStopped();
        reopen();
        assertRows(WRITES.get(0).after(), "after reopen");
    }

    @Test
    @DisplayName("an Error while a page change is logged aborts the statement, and the next one works")
    void errorWhileLoggingAPageChange() {
        for (Write write : WRITES) {
            open("change-" + write.sql().substring(0, 6));
            failNextRecord(PageChange.class);

            assertThrows(Error.class, () -> run(write.sql()), write.sql());

            assertRows(BEFORE, "after the failure: " + write.sql());
            assertNull(run(write.sql()), "the retry: " + write.sql());
            assertRows(write.after(), "after the retry: " + write.sql());
            reopen();
            assertRows(write.after(), "after reopen: " + write.sql());
            engine.close();
        }
        engine = null;
    }

    @Test
    @DisplayName("an Error while COMMIT is logged leaves no COMMIT for the next fsync to write")
    void errorWhileLoggingTheCommit() {
        open("oom-commit");
        failNextRecord(Commit.class);

        assertThrows(Error.class, () -> run(WRITES.get(0).sql()));
        assertRows(BEFORE, "after the failure");
        assertNull(run("INSERT INTO t (id, name) VALUES (4, 'd')"));

        reopen();
        assertRows(List.of("1|a", "2|b", "4|d"), "after reopen");
    }

    @Test
    @DisplayName("an Error writing an evicted page keeps the page's committed rows")
    void errorEvictingAPage() {
        open("evict");
        createWide();
        io.failOnce("t.tbl", Point.WRITE, new Error("injected"));

        assertThrows(Error.class, () -> {
            for (int id = 0; id < 80; id++) {
                assertNull(run(wideInsert(id)));
            }
        });

        assertEquals(1, io.fired(), "precondition: the page of t was evicted");
        assertRows(BEFORE, "after the failed eviction");
        assertNull(run(WRITES.get(0).sql()));
        reopen();
        assertRows(WRITES.get(0).after(), "after reopen");
    }

    @Test
    @DisplayName("a failed index rebuild: the table refuses statements until a rebuild works, and never reads the old index")
    void failedRebuildMakesIndexesStale() {
        open("stale");
        createWide();
        for (int id = 0; id < 60; id++) {
            assertNull(run(wideInsert(id)));
        }
        refuseNextCommitAndBreakReads(new IOException("injected read failure"));

        String failed = run(wideInsert(100));
        assertTrue(failed.contains("commit refused"), failed);

        for (String sql : List.of("SELECT c0 FROM wide WHERE id = 100", wideInsert(100),
                "DELETE FROM wide WHERE id = 999", "UPDATE wide SET c0 = 'y' WHERE id = 999",
                "CREATE INDEX wide_c0 ON wide (c0)")) {
            String error = run(sql);
            assertTrue(error != null && error.contains("stale"), sql.substring(0, 20) + ": " + error);
        }
        assertRows(BEFORE, "another table is not affected");

        io.heal();
        assertNull(run(wideInsert(100)), "the key of the aborted insert is still in the old index");
        assertEquals(1, engine.doQuery("SELECT c0 FROM wide WHERE id = 100").getRows().size());
    }

    @Test
    @DisplayName("an Error in the index rebuild after an abort keeps the first error and marks the indexes stale")
    void errorInTheRebuild() {
        open("stale-error");
        createWide();
        for (int id = 0; id < 60; id++) {
            assertNull(run(wideInsert(id)));
        }
        refuseNextCommitAndBreakReads(new Error("injected"));

        String failed = run(wideInsert(100));

        assertTrue(failed != null && failed.contains("commit refused"), failed);
        io.heal();
        assertNull(run(wideInsert(100)));
    }

    @Test
    @DisplayName("a duplicate INSERT on a table of many pages reads no more than the page it would have used")
    void duplicateInsertRebuildsNothing() {
        open("duplicate");
        String pad = "x".repeat(200);
        assertNull(run("CREATE TABLE big (id INTEGER, pad VARCHAR(255))"));
        assertNull(engine.doCreateIndex("CREATE UNIQUE INDEX big_id ON big (id)").getErrorMessage());
        for (int id = 0; id < 100; id++) {
            assertNull(run("INSERT INTO big (id, pad) VALUES (" + id + ", '" + pad + "')"));
        }
        engine.startTracing();
        TableIndex<?> index = engine.tableForTest("big").getIndexes().get(0);

        String error = run("INSERT INTO big (id, pad) VALUES (0, '" + pad + "')");

        assertTrue(error.contains("Duplicate key"), error);
        assertTrue(engine.snapshot().pagesRead().size() <= 1, "pages read: " + engine.snapshot().pagesRead());
        assertSame(index, engine.tableForTest("big").getIndexes().get(0), "the index was rebuilt");
    }

    @Test
    @DisplayName("UPDATE and DELETE that match no row rebuild no index")
    void statementThatChangedNoPageRebuildsNothing() {
        open("no-match");
        TableIndex<?> index = engine.tableForTest("t").getIndexes().get(0);

        assertNull(run("UPDATE t SET name = 'z' WHERE id = 9"));
        assertNull(run("DELETE FROM t WHERE id = 9"));

        assertSame(index, engine.tableForTest("t").getIndexes().get(0));
    }

    /** A fresh database with two rows in t and a unique index on its id. */
    private void open(String name) {
        db = tempDir.resolve(name.trim());
        engine = TestEngines.open(db, io);
        assertNull(run("CREATE TABLE t (id INTEGER, name VARCHAR(20))"));
        assertNull(engine.doCreateIndex("CREATE UNIQUE INDEX idx ON t (id)").getErrorMessage());
        assertNull(run("INSERT INTO t (id, name) VALUES (1, 'a')"));
        assertNull(run("INSERT INTO t (id, name) VALUES (2, 'b')"));
    }

    private void reopen() {
        engine.close();
        engine = TestEngines.open(db, io);
    }

    private String run(String sql) {
        return SqlInput.run(engine, sql).getErrorMessage();
    }

    private void assertRows(List<String> expected, String when) {
        assertEquals(expected, rows("SELECT * FROM t"), when);
        for (String row : expected) {
            String id = row.substring(0, row.indexOf('|'));
            assertEquals(List.of(row), rows("SELECT * FROM t WHERE id = " + id), when + ", index lookup");
        }
    }

    private List<String> rows(String sql) {
        var result = engine.doQuery(sql);
        assertNull(result.getErrorMessage());
        return result.getRows().stream().map(row -> String.join("|", row)).sorted().toList();
    }

    private void assertLogStopped() {
        String error = run("INSERT INTO t (id, name) VALUES (9, 'later')");
        assertNotNull(error, "the log accepted a write after it failed");
        assertTrue(!error.contains("outcome is unknown"), "nothing of this statement was logged: " + error);
    }

    private static void assertOutcomeUnknown(String error) {
        assertNotNull(error);
        assertTrue(error.contains("outcome is unknown"), error);
        assertTrue(error.contains("may appear after a reopen"), error);
        assertTrue(error.contains("reopen the database and check before retrying"), error);
    }

    private void failNextRecord(Class<?> type) {
        boolean[] done = {false};
        engine.walForTest().setAppendListener(entry -> {
            if (!done[0] && type.isInstance(entry.record())) {
                done[0] = true;
                throw new Error("injected");
            }
        });
    }

    /** The next COMMIT is refused, and from then on wide.tbl cannot be read, so the rebuild after the abort fails. */
    private void refuseNextCommitAndBreakReads(Throwable readFailure) {
        boolean[] done = {false};
        engine.walForTest().setAppendListener(entry -> {
            if (!done[0] && entry.record() instanceof Commit) {
                done[0] = true;
                io.failAlways("wide.tbl", Point.READ, readFailure);
                throw new IllegalStateException("commit refused");
            }
        });
    }

    /** Fifteen strings of 250 characters make one row per page, so 60 rows do not fit the pool. */
    private void createWide() {
        String columns = IntStream.range(0, 15).mapToObj(i -> "c" + i + " VARCHAR(255)").collect(Collectors.joining(", "));
        assertNull(run("CREATE TABLE wide (id INTEGER, " + columns + ")"));
        assertNull(engine.doCreateIndex("CREATE UNIQUE INDEX wide_id ON wide (id)").getErrorMessage());
    }

    private static String wideInsert(int id) {
        String columns = IntStream.range(0, 15).mapToObj(i -> "c" + i).collect(Collectors.joining(", "));
        String value = "'" + "x".repeat(250) + "'";
        String values = IntStream.range(0, 15).mapToObj(i -> value).collect(Collectors.joining(", "));
        return "INSERT INTO wide (id, " + columns + ") VALUES (" + id + ", " + values + ")";
    }
}
