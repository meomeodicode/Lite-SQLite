package lite.sqlite.server.queryengine;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.io.File;
import java.nio.file.Path;
import java.util.List;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * D-020: a statement that fails after it changed pages leaves the table as it was. The failure here
 * comes after every row is changed in memory (the unique-index rebuild at the end of UPDATE), the
 * gap D-010 left open. Checked in memory, through the index, and after close + reopen, because
 * close() writes every dirty page.
 */
@DisplayName("Statement abort E2E")
class StatementAbortE2ETest {

    @TempDir
    Path tempDir;

    private QueryEngineImpl engine;

    @AfterEach
    void tearDown() {
        if (engine != null) {
            engine.close();
        }
    }

    @Test
    @DisplayName("UPDATE that breaks a unique index errors, and no row changes")
    void updateBreakingUniqueIndexChangesNothing() {
        File dbDirectory = tempDir.resolve("database").toFile();
        engine = new QueryEngineImpl(dbDirectory);
        ok("CREATE TABLE users (id INTEGER, email VARCHAR(30))");
        ok("INSERT INTO users (id, email) VALUES (1, 'a@x.com')");
        ok("INSERT INTO users (id, email) VALUES (2, 'b@x.com')");
        assertNull(engine.doCreateIndex("CREATE UNIQUE INDEX idx_email ON users (email)").getErrorMessage());
        List<List<String>> before = List.of(List.of("1", "a@x.com"), List.of("2", "b@x.com"));

        assertNotNull(engine.doUpdate("UPDATE users SET email = 'same@x.com'").getErrorMessage(),
                "two rows with the same email under a unique index");

        assertEquals(before, engine.doQuery("SELECT * FROM users").getRows(), "rows in memory");
        assertEquals(List.of(List.of("2", "b@x.com")),
                engine.doQuery("SELECT * FROM users WHERE email = 'b@x.com'").getRows(), "index lookup");
        engine.close();
        engine = new QueryEngineImpl(dbDirectory);
        assertEquals(before, engine.doQuery("SELECT * FROM users").getRows(), "rows after reopen");
    }

    private void ok(String sql) {
        assertNull(engine.doUpdate(sql).getErrorMessage(), sql);
    }

    /**
     * US3 scenario 1 and the user's prediction of 2026-12-15. While every commit still flushes (D-015)
     * the disk copy is current, so this can only fail once T033 removes the flush; recheck at T036.
     */
    @Test
    @DisplayName("a failed UPDATE keeps rows committed on the same page, now and after a later write and a reopen")
    void committedRowsSurviveALaterFailureOnTheirPage() {
        File dbDirectory = tempDir.resolve("database").toFile();
        engine = new QueryEngineImpl(dbDirectory);
        ok("CREATE TABLE users (id INTEGER, email VARCHAR(30))");
        assertNull(engine.doCreateIndex("CREATE UNIQUE INDEX idx_email ON users (email)").getErrorMessage());
        ok("INSERT INTO users (id, email) VALUES (1, 'a@x.com')");
        ok("INSERT INTO users (id, email) VALUES (2, 'b@x.com')");

        assertNotNull(engine.doUpdate("UPDATE users SET email = 'same@x.com'").getErrorMessage());

        assertEquals(List.of(List.of("1", "a@x.com"), List.of("2", "b@x.com")),
                engine.doQuery("SELECT * FROM users").getRows(), "right after the failure");
        // A later change gives the page a newer LSN. If a committed row were missing from it by then,
        // recovery would skip that row's record and the loss would be permanent.
        ok("INSERT INTO users (id, email) VALUES (3, 'c@x.com')");
        engine.close();
        engine = new QueryEngineImpl(dbDirectory);
        assertEquals(List.of(List.of("1", "a@x.com"), List.of("2", "b@x.com"), List.of("3", "c@x.com")),
                engine.doQuery("SELECT * FROM users").getRows(), "after a later write and a reopen");
    }
}
