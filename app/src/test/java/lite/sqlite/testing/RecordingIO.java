package lite.sqlite.testing;

import java.io.Closeable;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import lite.sqlite.server.storage.io.FileIO;
import lite.sqlite.server.storage.io.FileIOProvider;

/**
 * Wraps any {@link FileIOProvider} and records every write, force and truncate in call order, so a
 * test can count forces per file and check ordering (WAL force before data write). It can also make
 * {@code force} of one file fail, to model a disk that refuses to sync (research R-7).
 */
public final class RecordingIO implements FileIOProvider {

    public enum Op { WRITE, FORCE, TRUNCATE }

    /** One call. {@code file} is the file name only, e.g. {@code wal.log} or {@code t.tbl}. */
    public record Call(String file, Op op, long position, int length) {}

    private final FileIOProvider delegate;
    private final List<Call> calls = new ArrayList<>();
    private String failForceOf;

    public RecordingIO(FileIOProvider delegate) {
        this.delegate = delegate;
    }

    /** From now on, {@code force} of the file with this name throws. Null turns the fault off. */
    public synchronized void failForceOf(String fileName) {
        this.failForceOf = fileName;
    }

    public synchronized List<Call> calls() {
        return List.copyOf(calls);
    }

    public synchronized void clear() {
        calls.clear();
    }

    public synchronized long count(String fileName, Op op) {
        return calls.stream().filter(c -> c.file.equals(fileName) && c.op == op).count();
    }

    /** Calls whose file name ends with {@code suffix}, e.g. {@code .tbl}. */
    public synchronized long countSuffix(String suffix, Op op) {
        return calls.stream().filter(c -> c.file.endsWith(suffix) && c.op == op).count();
    }

    @Override
    public FileIO open(Path file) throws IOException {
        return new Handle(file.getFileName().toString(), delegate.open(file));
    }

    @Override
    public void replace(Path from, Path to) throws IOException {
        delegate.replace(from, to);
    }

    @Override
    public Closeable lock(Path file) throws IOException {
        return delegate.lock(file);
    }

    private synchronized void record(String file, Op op, long position, int length) {
        calls.add(new Call(file, op, position, length));
    }

    private synchronized boolean forceFails(String file) {
        return file.equals(failForceOf);
    }

    private final class Handle implements FileIO {
        private final String name;
        private final FileIO inner;

        Handle(String name, FileIO inner) {
            this.name = name;
            this.inner = inner;
        }

        @Override
        public int read(long position, ByteBuffer dst) throws IOException {
            return inner.read(position, dst);
        }

        @Override
        public void write(long position, ByteBuffer src) throws IOException {
            record(name, Op.WRITE, position, src.remaining());
            inner.write(position, src);
        }

        @Override
        public long size() throws IOException {
            return inner.size();
        }

        @Override
        public void force() throws IOException {
            if (forceFails(name)) {
                record(name, Op.FORCE, -1, -1);
                throw new IOException("RecordingIO: injected force failure on " + name);
            }
            inner.force();
            record(name, Op.FORCE, -1, 0);
        }

        @Override
        public void truncate(long size) throws IOException {
            record(name, Op.TRUNCATE, size, 0);
            inner.truncate(size);
        }

        @Override
        public void close() throws IOException {
            inner.close();
        }
    }
}
