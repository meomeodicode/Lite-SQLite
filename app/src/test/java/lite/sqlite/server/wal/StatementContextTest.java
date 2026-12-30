package lite.sqlite.server.wal;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.io.IOException;
import java.nio.file.Path;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import lite.sqlite.server.storage.BasicFileManager;
import lite.sqlite.server.storage.Block;
import lite.sqlite.server.storage.buffer.BufferPool;
import lite.sqlite.server.storage.io.RandomAccessFileIO;
import lite.sqlite.server.storage.record.PageLog;

/** After the commit point the statement is durable, whatever the work that follows it does. */
@DisplayName("Statement context after the commit point")
class StatementContextTest {

    @TempDir
    Path tempDir;

    @Test
    @DisplayName("an Error in the callback still releases the frames")
    void errorInTheCallbackReleasesFrames() throws IOException {
        assertFramesReleased(new Error("injected"), true);
    }

    @Test
    @DisplayName("an exception in the callback does not turn a committed statement into a failed one")
    void exceptionInTheCallbackIsNotAFailure() throws IOException {
        assertFramesReleased(new IllegalStateException("injected"), false);
    }

    private void assertFramesReleased(Throwable thrown, boolean propagates) throws IOException {
        BasicFileManager files = new BasicFileManager(tempDir.toFile());
        try (WalWriter wal = WalWriter.open(RandomAccessFileIO.PROVIDER, tempDir.resolve(WalWriter.FILE_NAME))) {
            BufferPool pool = new BufferPool(2, files, wal);
            Block block = files.append("t.tbl");
            pool.pinBlock(block);
            StatementContext statement = new StatementContext(wal, pool, changed -> {
                if (thrown instanceof Error error) {
                    throw error;
                }
                throw (RuntimeException) thrown;
            });
            statement.beforeChange(block);
            statement.logChange(block, PageLog.Op.INSERT, 0, new byte[4]);

            if (propagates) {
                assertThrows(Throwable.class, statement::commit);
            } else {
                assertDoesNotThrow(statement::commit);
            }

            assertEquals(StatementContext.State.COMMITTED, statement.state());
            assertEquals(0, pool.restore(statement.id()), "frames still owned by the committed statement");
        } finally {
            files.close();
        }
    }
}
