package lite.sqlite.server.queryengine;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import lite.sqlite.events.LoggingEventEmitter;

/** Which statements publish a change event. {@link EventFailureE2ETest} covers events that cannot be sent. */
@DisplayName("Change events E2E")
class ChangeEventE2ETest {

    @TempDir
    Path tempDir;

    @Test
    @DisplayName("one event line per successful INSERT, UPDATE and DELETE, also for no rows; none for anything else")
    void oneLinePerSuccessfulWrite() throws IOException {
        Path events = tempDir.resolve("events.ndjson");
        QueryEngineImpl engine = new QueryEngineImpl(tempDir.resolve("database").toFile(), new LoggingEventEmitter(events));
        try {
            ok(engine, "CREATE TABLE t (id INTEGER, name VARCHAR(20))");
            assertNull(engine.doCreateIndex("CREATE UNIQUE INDEX i ON t (id)").getErrorMessage());
            ok(engine, "INSERT INTO t (id, name) VALUES (1, 'a')");
            ok(engine, "INSERT INTO t (id, name) VALUES (2, 'b')");
            assertNotNull(engine.doUpdate("INSERT INTO t (id, name) VALUES (1, 'c')").getErrorMessage());
            assertNotNull(engine.doUpdate("UPDATE t SET id = 7").getErrorMessage());
            assertNull(engine.doQuery("SELECT * FROM t").getErrorMessage());
            ok(engine, "UPDATE t SET name = 'z'");
            ok(engine, "UPDATE t SET name = 'y' WHERE id = 99");
            ok(engine, "DELETE FROM t WHERE id = 1");
            ok(engine, "DELETE FROM t WHERE id = 99");
        } finally {
            engine.close();
        }

        List<String> seen = new ArrayList<>();
        for (String line : Files.readAllLines(events)) {
            assertTrue(line.startsWith("{") && line.endsWith("}"), line);
            seen.add(field(line, "event_type") + " " + field(line, "table") + " " + field(line, "rows_affected"));
        }
        assertEquals(List.of("ROWS_INSERTED t 1", "ROWS_INSERTED t 1", "ROWS_UPDATED t 2", "ROWS_UPDATED t 0",
                "ROWS_DELETED t 1", "ROWS_DELETED t 0"), seen);
    }

    private static void ok(QueryEngineImpl engine, String sql) {
        assertNull(engine.doUpdate(sql).getErrorMessage(), sql);
    }

    private static String field(String json, String name) {
        Matcher m = Pattern.compile("\"" + name + "\":\"?(\\w+)").matcher(json);
        assertTrue(m.find(), name + " missing in " + json);
        return m.group(1);
    }
}
