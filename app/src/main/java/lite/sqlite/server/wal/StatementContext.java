package lite.sqlite.server.wal;

import java.io.IOException;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.function.Consumer;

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
    private final Consumer<Block> onPageCommitted;
    private final Set<Block> changedBlocks = new LinkedHashSet<>();
    private State state = State.ACTIVE;

    public StatementContext(WalWriter wal, BufferPool pool) {
        this(wal, pool, block -> {});
    }

    /**
     * @param onPageCommitted called for each page the statement changed, once it is committed. Should not
     *     throw, as the statement can no longer fail. Not called on abort, which leaves no page changed
     */
    public StatementContext(WalWriter wal, BufferPool pool, Consumer<Block> onPageCommitted) {
        this.wal = wal;
        this.pool = pool;
        this.onPageCommitted = onPageCommitted;
        this.id = wal.nextStatementId();
    }

    public long id() {
        return id;
    }

    public State state() {
        return state;
    }

    /** Whether the statement took any page to change it. If not, no page and no index differs from before it. */
    public boolean changedPages() {
        return !changedBlocks.isEmpty();
    }

    /** Takes the page before it changes, so abort can put it back even if logging the change then fails. */
    @Override
    public void beforeChange(Block block) {
        requireActive();
        pool.own(block, id);
        changedBlocks.add(block);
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
     * once the statement is durable; then releases its frames. They stay dirty: eviction or close writes
     * them later, and until then recovery can rebuild them from the log.
     *
     * <p>Once COMMIT is appended, a failure here is a {@link CommitOutcomeUnknownException}; an
     * {@code Error} is rethrown with that exception attached as suppressed.
     */
    public void commit() throws IOException {
        requireActive();
        long commitLsn = wal.append(new Commit(id)); // a failure up to here: certainly not stored
        try {
            wal.forceUpTo(commitLsn);
        } catch (IOException | RuntimeException e) {
            throw new CommitOutcomeUnknownException(e);
        } catch (Error e) {
            e.addSuppressed(new CommitOutcomeUnknownException(null));
            throw e;
        }
        state = State.COMMITTED;
        try {
            changedBlocks.forEach(onPageCommitted); // before the release, while the pool still has to keep the pages
        } catch (RuntimeException e) {
            System.err.println("WARNING: statement " + id + " is committed, but the work after the commit failed: " + e);
        } finally {
            pool.releaseOwnership(id);
        }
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
