package lite.sqlite.server.wal;

import java.io.IOException;

import lite.sqlite.server.storage.Block;
import lite.sqlite.server.storage.buffer.BufferPool;
import lite.sqlite.server.storage.record.PageLog;
import lite.sqlite.server.wal.WalRecord.Commit;
import lite.sqlite.server.wal.WalRecord.PageChange;

/**
 * One write statement, which is one transaction (D-002). Logs each page change, owns the frames it
 * dirtied until it ends, and ends exactly once:
 *
 * <pre>
 * ACTIVE --commit(): COMMIT appended and forced--> COMMITTED  (frames released, still dirty)
 *   |
 *   +----abort(), or commit() threw--------------> ABORTED    (owned frames restored, D-024)
 * </pre>
 *
 * The commit point is the fsync inside {@link #commit()} (FR-002). A commit that throws leaves the
 * statement ACTIVE so the caller aborts it.
 */
public final class StatementContext implements PageLog {

    public enum State { ACTIVE, COMMITTED, ABORTED }

    private final long id;
    private final WalWriter wal;
    private final BufferPool pool;
    private State state = State.ACTIVE;

    public StatementContext(WalWriter wal, BufferPool pool) {
        this.wal = wal;
        this.pool = pool;
        this.id = wal.nextStatementId();
    }

    public long id() {
        return id;
    }

    public State state() {
        return state;
    }

    /** Takes the page before it changes, so abort can put it back even if logging the change then fails. */
    @Override
    public void beforeChange(Block block) {
        requireActive();
        pool.own(block, id);
    }

    @Override
    public long logChange(Block block, Op op, int slot, byte[] rowBytes) throws IOException {
        requireActive();
        PageChange change = switch (op) {
            case INSERT -> PageChange.insert(id, block.getFileName(), block.getBlockNum(), slot, rowBytes);
            case UPDATE -> PageChange.update(id, block.getFileName(), block.getBlockNum(), slot, rowBytes);
            case DELETE -> PageChange.delete(id, block.getFileName(), block.getBlockNum(), slot);
        };
        return wal.append(change);
    }

    /**
     * Appends COMMIT and forces the log through it: one fsync for the whole statement. Returns only
     * once the statement is durable; then releases its frames (they stay dirty and are written by the
     * caller's flush, D-015, or later by eviction).
     */
    public void commit() throws IOException {
        requireActive();
        long commitLsn = wal.append(new Commit(id));
        wal.forceUpTo(commitLsn);
        state = State.COMMITTED;
        pool.releaseOwnership(id);
    }

    /** Puts the pages this statement changed back to what they were before it (D-024). No-op after commit, and safe to call twice. */
    public void abort() {
        if (state != State.ACTIVE) {
            return;
        }
        state = State.ABORTED;
        pool.restore(id);
    }

    private void requireActive() {
        if (state != State.ACTIVE) {
            throw new IllegalStateException("statement " + id + " is " + state);
        }
    }
}
