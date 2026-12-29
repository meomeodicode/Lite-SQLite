package lite.sqlite.server.queryengine;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** FR-011: a write that would grow the log past its limit fails clearly; the database stays readable. */
@DisplayName("Log size limit E2E")
class LogLimitE2ETest {

    @TempDir
    Path tempDir;

    @Test
    @DisplayName("a statement past the limit fails, changes nothing, and the rows survive a reopen")
    void statementPastTheLimitFails() {
        Path db = tempDir.resolve("db");
        QueryEngineImpl engine = new QueryEngineImpl(db.toFile());
        assertNull(engine.doUpdate("CREATE TABLE t (id INTEGER, name VARCHAR(20))").getErrorMessage());
        assertNull(engine.doUpdate("INSERT INTO t (id, name) VALUES (1, 'alice')").getErrorMessage());
        engine.setLogSizeLimitForTest(100);

        String error = engine.doUpdate("INSERT INTO t (id, name) VALUES (2, 'bob')").getErrorMessage();

        assertNotNull(error, "the INSERT went past the limit");
        assertTrue(error.contains("log is full"), error);
        assertEquals(List.of(List.of("1", "alice")), engine.doQuery("SELECT * FROM t").getRows());
        engine.close();
        QueryEngineImpl reopened = new QueryEngineImpl(db.toFile());
        assertEquals(List.of(List.of("1", "alice")), reopened.doQuery("SELECT * FROM t").getRows());
        reopened.close();
    }

    /**
     * The row is on its page and in the indexes before the COMMIT is written. If the COMMIT is refused,
     * the indexes must forget the row too, or a retry is wrongly called a duplicate.
     */
    @Test
    @DisplayName("an INSERT whose COMMIT does not fit leaves no trace in the unique index")
    void failedCommitLeavesTheIndexClean() throws Exception {
        Path db = tempDir.resolve("db");
        QueryEngineImpl engine = new QueryEngineImpl(db.toFile());
        assertNull(engine.doUpdate("CREATE TABLE t (id INTEGER, name VARCHAR(20))").getErrorMessage());
        assertNull(engine.doCreateIndex("CREATE UNIQUE INDEX idx_id ON t (id)").getErrorMessage());
        long before = Files.size(db.resolve("wal.log"));
        assertNull(engine.doUpdate("INSERT INTO t (id, name) VALUES (1, 'ann')").getErrorMessage());
        long after = Files.size(db.resolve("wal.log"));
        engine.setLogSizeLimitForTest(after + (after - before) - 1); // one byte short: the row fits, its COMMIT does not

        String error = engine.doUpdate("INSERT INTO t (id, name) VALUES (2, 'bob')").getErrorMessage();

        assertTrue(error != null && error.contains("log is full"), error);
        engine.setLogSizeLimitForTest(1 << 20);
        assertNull(engine.doUpdate("INSERT INTO t (id, name) VALUES (2, 'bob')").getErrorMessage(), "the retry");
        assertEquals(List.of(List.of("2", "bob")), engine.doQuery("SELECT * FROM t WHERE id = 2").getRows());
        engine.close();
        QueryEngineImpl reopened = new QueryEngineImpl(db.toFile());
        assertEquals(List.of(List.of("1", "ann"), List.of("2", "bob")), reopened.doQuery("SELECT * FROM t").getRows());
        reopened.close();
    }
}
