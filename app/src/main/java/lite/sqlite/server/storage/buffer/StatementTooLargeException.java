package lite.sqlite.server.storage.buffer;

/**
 * A statement needs more frames than the pool has, and every frame holds a pinned page or a page
 * with uncommitted changes. Under no-steal those pages may not be written (D-016), so the statement
 * fails; the caller aborts it, which leaves the table as it was.
 */
public class StatementTooLargeException extends RuntimeException {

    public StatementTooLargeException(int poolCapacity) {
        super("statement too large: it needs more than the buffer pool's " + poolCapacity
                + " frames, and uncommitted pages may not be written to disk (no-steal)");
    }
}
