package lite.sqlite.cli.engineview;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Path;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import lite.sqlite.server.queryengine.QueryEngineImpl;
import lite.sqlite.server.queryengine.TestEngines;
import lite.sqlite.server.storage.io.RandomAccessFileIO;
import lite.sqlite.testing.FaultyIO;
import lite.sqlite.testing.FaultyIO.Point;

/** B32: the shell must not claim "changed nothing" when it cannot know. */
@DisplayName("Engine view after a failed commit")
class ShellFailureTest {

    @TempDir
    Path tempDir;

    @Test
    @DisplayName("an unknown outcome is not called 'changed nothing'; a certain failure still is")
    void unknownOutcome() {
        FaultyIO io = new FaultyIO(RandomAccessFileIO.PROVIDER);
        QueryEngineImpl engine = TestEngines.open(tempDir.resolve("db"), io);
        ShellSession session = new ShellSession(engine);
        session.run("CREATE TABLE t (id INTEGER);");
        io.failOnce("wal.log", Point.FORCE, new IOException("injected"));

        session.run("INSERT INTO t (id) VALUES (1);");

        assertTrue(!session.how().contains("changed nothing"), session.how());
        assertTrue(session.how().contains("unknown"), session.how());

        session.run("INSERT INTO t (id) VALUES (2);"); // the log has stopped: certainly not stored
        assertEquals("The statement failed and changed nothing.", session.how());
        engine.close();
    }
}
