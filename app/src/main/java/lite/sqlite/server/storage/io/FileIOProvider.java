package lite.sqlite.server.storage.io;

import java.io.IOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;

/**
 * Opens files. A provider, not a single {@link FileIO}, because a simulated power loss must hit
 * every open file at the same instant.
 */
@FunctionalInterface
public interface FileIOProvider {

    /** Opens {@code file} for reading and writing, creating it if absent. */
    FileIO open(Path file) throws IOException;

    /**
     * Renames {@code from} over {@code to}, replacing it in one step (D-004). Every handle on either
     * file must be closed first, because Windows refuses to move an open file. The rename does not
     * make {@code from}'s data durable: force it before calling this, or a crash can leave {@code to}
     * holding bytes that never reached the disk.
     */
    default void replace(Path from, Path to) throws IOException {
        try {
            Files.move(from, to, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (AtomicMoveNotSupportedException e) {
            Files.move(from, to, StandardCopyOption.REPLACE_EXISTING);
        }
    }
}
