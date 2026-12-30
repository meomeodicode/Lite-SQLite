package lite.sqlite.server.storage.io;

import java.io.Closeable;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Production {@link FileIO}: a {@code RandomAccessFile} in {@code "rw"} mode. Writes go to the OS
 * page cache; durability comes only from {@link #force}. This replaces the old {@code "rws"} mode,
 * which synced every single write.
 *
 * <p>All I/O goes through the {@code RandomAccessFile}, never its channel: a {@code FileChannel} closes
 * itself when its thread is interrupted, which broke the file until restart (B34). The methods are
 * synchronized because a read or write is a seek and then a transfer.
 */
public final class RandomAccessFileIO implements FileIO {

    /** Opens real files on the local file system. */
    public static final FileIOProvider PROVIDER = new FileIOProvider() {
        @Override
        public FileIO open(Path file) throws IOException {
            return new RandomAccessFileIO(file);
        }

        @Override
        public Closeable lock(Path file) throws IOException {
            return lockFile(file);
        }
    };

    /**
     * Locks held by this JVM. The OS lock alone is not enough inside one process: on POSIX, closing
     * any handle on a file drops all of the process's locks on it, so a refused second attempt would
     * silently release the first holder's lock. This set refuses before the file is opened.
     */
    private static final Set<Path> LOCKED_HERE = ConcurrentHashMap.newKeySet();

    /** The most bytes in one call, so a large transfer needs no native buffer of its own size. */
    private static final int CHUNK = 1 << 20;

    private final RandomAccessFile file;

    public RandomAccessFileIO(Path path) throws IOException {
        this.file = new RandomAccessFile(path.toFile(), "rw");
    }

    private static Closeable lockFile(Path file) throws IOException {
        // The real path of the directory, so two spellings of one path are the same lock.
        Path key = file.toAbsolutePath().getParent().toRealPath().resolve(file.getFileName());
        if (!LOCKED_HERE.add(key)) {
            throw new IOException(key + " is locked by this process");
        }
        FileChannel channel = null;
        try {
            channel = FileChannel.open(key, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
            FileLock lock = channel.tryLock();
            if (lock == null) {
                throw new IOException(key + " is locked by another process");
            }
        } catch (IOException | RuntimeException e) {
            if (channel != null) {
                channel.close();
            }
            LOCKED_HERE.remove(key);
            throw e;
        }
        FileChannel held = channel;
        AtomicBoolean released = new AtomicBoolean(); // a second close must not free a later holder's entry
        return () -> {
            if (released.compareAndSet(false, true)) {
                try {
                    held.close(); // releases the OS lock; the file stays, since deleting it would race with the next open
                } finally {
                    LOCKED_HERE.remove(key);
                }
            }
        };
    }

    @Override
    public synchronized int read(long position, ByteBuffer dst) throws IOException {
        int length = dst.remaining();
        if (length == 0) {
            return 0;
        }
        byte[] bytes = dst.hasArray() ? dst.array() : new byte[length];
        int offset = dst.hasArray() ? dst.arrayOffset() + dst.position() : 0;
        file.seek(position);
        int total = 0;
        while (total < length) {
            int n = file.read(bytes, offset + total, Math.min(length - total, CHUNK));
            if (n < 0) {
                break;
            }
            total += n;
        }
        if (dst.hasArray()) {
            dst.position(dst.position() + total);
        } else {
            dst.put(bytes, 0, total);
        }
        return total == 0 ? -1 : total;
    }

    @Override
    public synchronized void write(long position, ByteBuffer src) throws IOException {
        if (!src.hasRemaining()) {
            return;
        }
        file.seek(position);
        byte[] chunk = src.hasArray() ? null : new byte[Math.min(src.remaining(), CHUNK)];
        while (src.hasRemaining()) {
            int n = Math.min(src.remaining(), CHUNK);
            if (chunk == null) {
                file.write(src.array(), src.arrayOffset() + src.position(), n);
                src.position(src.position() + n);
            } else {
                src.get(chunk, 0, n);
                file.write(chunk, 0, n);
            }
        }
    }

    @Override
    public synchronized long size() throws IOException {
        return file.length();
    }

    @Override
    public synchronized void force() throws IOException {
        file.getFD().sync();
    }

    @Override
    public synchronized void truncate(long size) throws IOException {
        if (size < file.length()) { // setLength would also grow the file
            file.setLength(size);
        }
    }

    @Override
    public synchronized void close() throws IOException {
        file.close();
    }
}
