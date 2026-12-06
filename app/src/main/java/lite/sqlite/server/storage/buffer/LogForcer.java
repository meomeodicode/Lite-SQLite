package lite.sqlite.server.storage.buffer;

import java.io.IOException;

/**
 * What the buffer pool needs from the log to keep the WAL rule: before a page is written, every log
 * record up to the page's {@code pageLSN} must be durable (D-018). Defined here, next to its only
 * caller, so the storage layer does not depend on the WAL package.
 */
@FunctionalInterface
public interface LogForcer {

    /** Returns once every record with LSN {@code <= lsn} is durable. Does nothing if it already is. */
    void forceUpTo(long lsn) throws IOException;

    /** For pools that run without a log (unit tests, tools). */
    LogForcer NONE = lsn -> { };
}
