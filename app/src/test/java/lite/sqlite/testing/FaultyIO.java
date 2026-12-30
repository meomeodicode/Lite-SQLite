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
 * The production provider with faults a test can arm: the next read, write or force of one file
 * throws an exception or an {@code Error}. It also notes every open and every change, so a test can
 * show that a closed engine touches nothing.
 */
public final class FaultyIO implements FileIOProvider {

    public enum Point {
        READ,
        /** Nothing is written. */
        WRITE,
        /** Nothing is forced; earlier writes stay in the file. */
        FORCE
    }

    private final FileIOProvider delegate;
    private final List<String> calls = new ArrayList<>();
    private String file;
    private Point point;
    private Throwable failure;
    private boolean once;
    private int fired;

    public FaultyIO(FileIOProvider delegate) {
        this.delegate = delegate;
    }

    /** The next {@code point} on {@code fileName} throws {@code failure}; later ones work. */
    public synchronized void failOnce(String fileName, Point point, Throwable failure) {
        arm(fileName, point, failure, true);
    }

    /** Every {@code point} on {@code fileName} throws {@code failure} until {@link #heal}. */
    public synchronized void failAlways(String fileName, Point point, Throwable failure) {
        arm(fileName, point, failure, false);
    }

    public synchronized void heal() {
        failure = null;
    }

    /** How many times an armed fault was thrown. */
    public synchronized int fired() {
        return fired;
    }

    /** Opens, writes, forces and truncates so far, as "OPEN t.tbl". */
    public synchronized List<String> calls() {
        return List.copyOf(calls);
    }

    private void arm(String fileName, Point point, Throwable failure, boolean once) {
        this.file = fileName;
        this.point = point;
        this.failure = failure;
        this.once = once;
    }

    private synchronized void reach(String fileName, Point reached) throws IOException {
        if (failure == null || reached != point || !fileName.equals(file)) {
            return;
        }
        Throwable thrown = failure;
        if (once) {
            failure = null;
        }
        fired++;
        if (thrown instanceof IOException e) {
            throw e;
        }
        if (thrown instanceof RuntimeException e) {
            throw e;
        }
        throw (Error) thrown;
    }

    private synchronized void note(String call) {
        calls.add(call);
    }

    @Override
    public FileIO open(Path path) throws IOException {
        String name = path.getFileName().toString();
        note("OPEN " + name);
        FileIO inner = delegate.open(path);
        return new FileIO() {
            @Override
            public int read(long position, ByteBuffer dst) throws IOException {
                reach(name, Point.READ);
                return inner.read(position, dst);
            }

            @Override
            public void write(long position, ByteBuffer src) throws IOException {
                note("WRITE " + name);
                reach(name, Point.WRITE);
                inner.write(position, src);
            }

            @Override
            public long size() throws IOException {
                return inner.size();
            }

            @Override
            public void force() throws IOException {
                note("FORCE " + name);
                reach(name, Point.FORCE);
                inner.force();
            }

            @Override
            public void truncate(long size) throws IOException {
                note("TRUNCATE " + name);
                inner.truncate(size);
            }

            @Override
            public void close() throws IOException {
                inner.close();
            }
        };
    }

    @Override
    public Closeable lock(Path path) throws IOException {
        return delegate.lock(path);
    }
}
