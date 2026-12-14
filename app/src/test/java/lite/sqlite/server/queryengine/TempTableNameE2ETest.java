package lite.sqlite.server.queryengine;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.io.File;
import java.nio.file.Path;
import java.util.List;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** B03: opening the database deletes no table file, whatever its name (FR-018). */
@DisplayName("Table names starting with temp E2E")
class TempTableNameE2ETest {

    @TempDir
    Path tempDir;

    @Test
    @DisplayName("B03: table 'temperatures' and its rows survive a reopen")
    void tableNamedLikeATempFileSurvives() {
        File dbDirectory = tempDir.resolve("database").toFile();
        QueryEngineImpl engine = new QueryEngineImpl(dbDirectory);
        try {
            assertNull(engine.doUpdate("CREATE TABLE temperatures (id INTEGER, city VARCHAR(20))").getErrorMessage());
            assertNull(engine.doUpdate("INSERT INTO temperatures (id, city) VALUES (1, 'hue')").getErrorMessage());
        } finally {
            engine.close();
        }

        QueryEngineImpl reopened = new QueryEngineImpl(dbDirectory);
        try {
            assertEquals(List.of(List.of("1", "hue")), reopened.doQuery("SELECT * FROM temperatures").getRows());
        } finally {
            reopened.close();
        }
    }
}
