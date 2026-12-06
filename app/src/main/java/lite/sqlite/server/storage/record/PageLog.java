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
     * Records that {@code op} happened at {@code slot} of {@code block}, with the row's serialized
     * bytes for INSERT and UPDATE (null for DELETE), and marks the block dirty and owned by the
     * statement. Returns the change's LSN, which the page stores as its pageLSN.
     */
    long logChange(Block block, Op op, int slot, byte[] rowBytes) throws IOException;
}
