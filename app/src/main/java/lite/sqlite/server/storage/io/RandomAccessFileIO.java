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

    private final RandomAccessFile file;
    private final FileChannel channel;

    public RandomAccessFileIO(Path path) throws IOException {
        this.file = new RandomAccessFile(path.toFile(), "rw");
        this.channel = file.getChannel();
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
    public int read(long position, ByteBuffer dst) throws IOException {
        int total = 0;
        while (dst.hasRemaining()) {
            int n = channel.read(dst, position + total);
            if (n < 0) {
                return total == 0 ? -1 : total;
            }
            total += n;
        }
        return total;
    }

    @Override
    public void write(long position, ByteBuffer src) throws IOException {
        long at = position;
        while (src.hasRemaining()) {
            at += channel.write(src, at);
        }
    }

    @Override
    public long size() throws IOException {
        return channel.size();
    }

    @Override
    public void force() throws IOException {
        channel.force(true);
    }

    @Override
    public void truncate(long size) throws IOException {
        channel.truncate(size);
    }

    @Override
    public void close() throws IOException {
        file.close();
    }
}
