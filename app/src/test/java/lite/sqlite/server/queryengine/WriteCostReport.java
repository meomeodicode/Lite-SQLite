package lite.sqlite.server.queryengine;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.stream.Stream;

import lite.sqlite.events.NoOpEventEmitter;
import lite.sqlite.server.catalog.CatalogStore;
import lite.sqlite.server.storage.io.RandomAccessFileIO;
import lite.sqlite.testing.RecordingIO;
import lite.sqlite.testing.RecordingIO.Op;

/**
 * SC-007: fsyncs and bytes written per single-row INSERT, log and table pages apart. Not a test:
 * it prints counts, which do not depend on the machine. Run with {@code ./gradlew :app:runWriteCost}.
 */
public final class WriteCostReport {

    private static final int INSERTS = 1_000;

    private WriteCostReport() {
    }

    public static void main(String[] args) throws IOException {
        Path dir = Files.createTempDirectory("write-cost");
        try {
            RecordingIO io = new RecordingIO(RandomAccessFileIO.PROVIDER);
            QueryEngineImpl engine = new QueryEngineImpl(dir.toFile(), new NoOpEventEmitter(), new CatalogStore(dir, io), io);
            try {
                check(engine.doUpdate("CREATE TABLE t (id INTEGER, name VARCHAR(20))").getErrorMessage());
                io.clear();
                for (int i = 0; i < INSERTS; i++) {
                    check(engine.doUpdate("INSERT INTO t (id, name) VALUES (" + i + ", 'name" + i + "')").getErrorMessage());
                }
                System.out.printf("Per INSERT, over %d single-row inserts:%n", INSERTS);
                print(io, "log", "wal.log");
                print(io, "table pages", ".tbl");
            } finally {
                engine.close();
            }
        } finally {
            try (Stream<Path> files = Files.walk(dir)) {
                for (Path p : files.sorted(Comparator.reverseOrder()).toList()) {
                    Files.delete(p);
                }
            }
        }
    }

    private static void print(RecordingIO io, String label, String suffix) {
        long bytes = io.calls().stream()
                .filter(c -> c.op() == Op.WRITE && c.file().endsWith(suffix))
                .mapToLong(RecordingIO.Call::length)
                .sum();
        System.out.printf("  %-12s fsyncs %.3f   writes %.3f   bytes %.1f%n", label,
                io.countSuffix(suffix, Op.FORCE) / (double) INSERTS,
                io.countSuffix(suffix, Op.WRITE) / (double) INSERTS,
                bytes / (double) INSERTS);
    }

    private static void check(String error) {
        if (error != null) {
            throw new IllegalStateException(error);
        }
    }
}
