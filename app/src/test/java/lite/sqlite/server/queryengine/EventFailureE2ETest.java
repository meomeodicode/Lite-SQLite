package lite.sqlite.server.queryengine;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import lite.sqlite.events.api.EventEmitter;

/**
 * FR-010, B17: once the COMMIT is durable the statement succeeded. Telling the client otherwise
 * because the event could not be published invites a retry, and so a duplicate row.
 */
@DisplayName("Event failure after the commit E2E")
class EventFailureE2ETest {

    @TempDir
    Path tempDir;

    @Test
    @DisplayName("the emitter throws an unchecked exception: INSERT, UPDATE and DELETE still report success")
    void uncheckedFailure() {
        assertWritesSucceed(event -> {
            throw new IllegalStateException("broker rejected the event");
        });
    }

    @Test
    @DisplayName("the emitter throws an IOException: INSERT, UPDATE and DELETE still report success")
    void checkedFailure() {
        assertWritesSucceed(event -> {
            throw new IOException("broker is down");
        });
    }

    private void assertWritesSucceed(EventEmitter emitter) {
        QueryEngineImpl engine = new QueryEngineImpl(tempDir.resolve("database").toFile(), emitter);
        try {
            for (String sql : List.of(
                    "CREATE TABLE t (id INTEGER, name VARCHAR(20))",
                    "INSERT INTO t (id, name) VALUES (1, 'alice')",
                    "INSERT INTO t (id, name) VALUES (2, 'bob')",
                    "UPDATE t SET name = 'al' WHERE id = 1",
                    "DELETE FROM t WHERE id = 2")) {
                assertNull(engine.doUpdate(sql).getErrorMessage(), sql);
            }
            assertEquals(List.of(List.of("1", "al")), engine.doQuery("SELECT * FROM t").getRows());
        } finally {
            engine.close();
        }
    }
}
