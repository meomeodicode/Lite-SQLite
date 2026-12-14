package lite.sqlite.testing;

import java.io.Closeable;
import java.nio.file.Path;

import lite.sqlite.server.storage.io.RandomAccessFileIO;

/** A second process that takes the lock on {@code args[0]}, prints LOCKED, and holds it until killed. */
public final class LockHolder {

    private LockHolder() {
    }

    public static void main(String[] args) throws Exception {
        try (Closeable lock = RandomAccessFileIO.PROVIDER.lock(Path.of(args[0]))) {
            System.out.println("LOCKED");
            System.in.read(); // blocks; also ends if the parent test process dies
        }
    }
}
