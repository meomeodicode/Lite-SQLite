package lite.sqlite.server.storage.record;

import java.io.IOException;

import lite.sqlite.server.storage.Block;

/**
 * Where a record page reports each change before it counts: the running statement's log
 * (D-019). Defined next to its caller so the storage layer does not depend on the WAL package; the
 * WAL's {@code StatementContext} implements it.
 */
public interface PageLog {

    enum Op { INSERT, UPDATE, DELETE }

    /**
     * Called before a change touches the first byte of {@code block}, compaction included, and only
     * when the change is certain to succeed. The statement takes ownership of the page here, while it
     * can still be copied for abort (D-024).
     */
    void beforeChange(Block block);

    /**
     * Records that {@code op} happened at {@code slot} of {@code block}, with the row's serialized
     * bytes for INSERT and UPDATE (null for DELETE). Returns the change's LSN, which the page stores as its pageLSN.
     */
    long logChange(Block block, Op op, int slot, byte[] rowBytes) throws IOException;
}
