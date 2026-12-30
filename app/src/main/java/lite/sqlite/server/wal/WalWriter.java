package lite.sqlite.server.wal;

import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Path;
import java.util.List;
import java.util.function.Consumer;

import lite.sqlite.server.storage.buffer.LogForcer;
import lite.sqlite.server.storage.io.FileIO;
import lite.sqlite.server.storage.io.FileIOProvider;

/**
 * Appends records to {@code wal.log}. {@link #append} only buffers; {@link #forceUpTo} writes the
 * buffered tail and makes it durable with one fsync. LSN = byte offset just past a record (D-018),
 * so "durable up to lsn" is one comparison.
 *
 * <p>Fail-stop: after a write or fsync fails, by an exception or an {@code Error}, every later call
 * throws. Bytes that failed to sync may still sit in the OS page cache and reach disk with a later,
 * successful fsync, which would make a statement the client saw fail look committed. Postgres panics for the same reason ("fsyncgate",
 * 2018). Recovery is a restart.
 */
public final class WalWriter implements LogForcer, Closeable {

    public static final String FILE_NAME = "wal.log";
    /**
     * FR-011. Without a checkpoint (D-031) this is a lifetime limit: then the database only reads. The
     * limit is this or 1/8 of the heap, whichever is smaller, so that the heap that wrote a log can
     * open it again (D-033).
     */
    public static final long DEFAULT_SIZE_LIMIT = 1L << 30;

    private final FileIO file;
    private final ByteArrayOutputStream tail = new ByteArrayOutputStream();
    /** Offset where the buffered tail will be written; everything before it was written. */
    private long writtenEnd;
    private long appendedLsn;
    private long durableLsn;
    private long nextStatementId;
    private long sizeLimit;
    /** Whether the heap, not the cap, set {@link #sizeLimit}. */
    private boolean limitFromHeap;
    private Throwable failure;
    /** Told about every appended record, for display; null (the default) when nobody watches. */
    private Consumer<WalEntry> appendListener;

    private WalWriter(FileIO file, long end, long nextStatementId) {
        this.file = file;
        this.writtenEnd = end;
        this.appendedLsn = end;
        this.durableLsn = end;
        this.nextStatementId = nextStatementId;
        long heapShare = Runtime.getRuntime().maxMemory() / 8;
        this.limitFromHeap = heapShare < DEFAULT_SIZE_LIMIT;
        this.sizeLimit = Math.min(DEFAULT_SIZE_LIMIT, heapShare);
    }

    /**
     * A log that was read but not changed yet, so that recovery can still refuse to open the database
     * and leave every file as it was (D-027). {@link #start} turns it into a writer.
     */
    public static final class ExistingLog implements Closeable {
        private final FileIO file;
        private final WalReader.Result contents;

        private ExistingLog(FileIO file, WalReader.Result contents) {
            this.file = file;
            this.contents = contents;
        }

        public List<WalEntry> entries() {
            return contents.entries();
        }

        public WalReader.Result contents() {
            return contents;
        }

        /**
         * Cuts a torn tail (D-021) and makes the log durable. The writer appends after the last intact
         * record and continues statement ids after the highest one in the log, so ids stay unique across
         * restarts (research R-6).
         */
        public WalWriter start() throws IOException {
            if (contents.state() == WalReader.State.DAMAGED) { // cutting it would erase acknowledged commits
                throw new IllegalStateException(damageMessage(contents));
            }
            long maxId = 0;
            for (WalEntry e : contents.entries()) {
                maxId = Math.max(maxId, e.record().statementId());
            }
            // D-021, D-026: a crash can leave an unfinished write at the end. The reader stops there, so
            // anything appended after it would never be read again.
            long validEnd = contents.validEnd();
            if (file.size() > validEnd) {
                file.truncate(validEnd);
            }
            // Always, not only after a cut: if just the process died, the records read above may exist only
            // in the OS cache, and recovery is about to write pages that depend on them (research R-2).
            file.force();
            return new WalWriter(file, validEnd, maxId + 1);
        }

        @Override
        public void close() throws IOException {
            file.close();
        }
    }

    /** Why a DAMAGED log is refused, naming the file and offset (FR-014). */
    public static String damageMessage(WalReader.Result contents) {
        return FILE_NAME + " is damaged at offset " + contents.validEnd() + ": " + contents.commitsAfter()
                + " intact commits follow the bad record, so it is not an unfinished write; refusing to start";
    }

    /** Opens or creates the log and reads it, without changing it. */
    public static ExistingLog read(FileIOProvider io, Path walFile) throws IOException {
        FileIO file = io.open(walFile);
        try {
            return new ExistingLog(file, WalReader.read(file));
        } catch (IOException | RuntimeException e) {
            file.close();
            throw e;
        }
    }

    /** {@link #read} and {@link ExistingLog#start} in one step, for callers that do not recover tables. */
    public static WalWriter open(FileIOProvider io, Path walFile) throws IOException {
        ExistingLog log = read(io, walFile);
        try {
            return log.start();
        } catch (IOException | RuntimeException e) {
            log.close();
            throw e;
        }
    }

    /** A fresh id for the next statement. */
    public synchronized long nextStatementId() {
        return nextStatementId++;
    }

    /** Buffers {@code record}; returns its LSN. Not durable until {@link #forceUpTo} covers it. */
    public synchronized long append(WalRecord record) throws IOException {
        checkUsable();
        byte[] bytes = WalCodec.encode(record);
        if (appendedLsn + bytes.length > sizeLimit) { // refused before buffering: nothing changes (FR-011)
            throw new IOException("the log is full (" + sizeLimit + " bytes); the database accepts no more writes"
                    + (limitFromHeap ? "; the limit is 1/8 of the Java heap, so a larger -Xmx raises it" : ""));
        }
        // Before buffering: should the listener fail, no record may be left for a later force to write.
        if (appendListener != null) {
            appendListener.accept(new WalEntry(appendedLsn + bytes.length, record));
        }
        tail.write(bytes, 0, bytes.length);
        appendedLsn += bytes.length;
        return appendedLsn;
    }

    /** Writes the buffered tail and fsyncs once, unless {@code lsn} is already durable. */
    @Override
    public synchronized void forceUpTo(long lsn) throws IOException {
        if (lsn <= durableLsn) {
            return;
        }
        checkUsable();
        if (lsn > appendedLsn) {
            throw new IllegalArgumentException("LSN " + lsn + " was never appended (last " + appendedLsn + ")");
        }
        try {
            if (tail.size() > 0) {
                byte[] bytes = tail.toByteArray();
                file.write(writtenEnd, ByteBuffer.wrap(bytes));
                writtenEnd += bytes.length;
                tail.reset();
            }
            file.force();
            durableLsn = writtenEnd;
        } catch (Throwable e) {
            failure = e; // first and without allocating: the failure may be that memory ran out
            if (e instanceof Error error) {
                throw error;
            }
            throw new IOException("WAL write or fsync failed; the log is unusable until restart", e);
        }
    }

    /** {@code listener} runs inside {@link #append}: it must be quick and must not throw. */
    public synchronized void setAppendListener(Consumer<WalEntry> listener) {
        appendListener = listener;
    }

    /** For tests: a small limit instead of the computed one. */
    public synchronized void setSizeLimit(long bytes) {
        sizeLimit = bytes;
        limitFromHeap = false;
    }

    public synchronized long durableLsn() {
        return durableLsn;
    }

    public synchronized long appendedLsn() {
        return appendedLsn;
    }

    private void checkUsable() throws IOException {
        if (failure != null) {
            throw new IOException("WAL failed earlier and is unusable until restart", failure);
        }
    }

    /** Closes the file. Buffered, unforced records are dropped: nothing committed is among them. */
    @Override
    public synchronized void close() throws IOException {
        file.close();
    }
}
