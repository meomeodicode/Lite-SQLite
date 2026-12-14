package lite.sqlite.server.queryengine;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.BufferedReader;
import java.io.Closeable;
import java.io.File;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.zip.CRC32C;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import lite.sqlite.events.NoOpEventEmitter;
import lite.sqlite.server.catalog.CatalogStore;
import lite.sqlite.server.storage.io.FileIO;
import lite.sqlite.server.storage.io.FileIOProvider;
import lite.sqlite.server.storage.io.RandomAccessFileIO;
import lite.sqlite.server.wal.WalCodec;
import lite.sqlite.server.wal.WalRecord.Commit;
import lite.sqlite.testing.LockHolder;
import lite.sqlite.testing.SimulatedDisk;

/** B09, US4 scenario 6: only one process at a time can have a database open (FR-018). */
@DisplayName("Database lock E2E")
class DatabaseLockE2ETest {

    @TempDir
    Path tempDir;

    private File dbDirectory;
    private QueryEngineImpl engine;

    @BeforeEach
    void setUp() {
        dbDirectory = tempDir.resolve("database").toFile();
        engine = new QueryEngineImpl(dbDirectory);
        assertNull(engine.doUpdate("CREATE TABLE t (id INTEGER)").getErrorMessage());
        assertNull(engine.doUpdate("INSERT INTO t (id) VALUES (1)").getErrorMessage());
    }

    @AfterEach
    void tearDown() {
        if (engine != null) {
            engine.close();
        }
    }

    private void close() {
        engine.close();
        engine = null;
    }

    private Path file(String name) {
        return dbDirectory.toPath().resolve(name);
    }

    private void assertOpensWithItsRow() {
        engine = new QueryEngineImpl(dbDirectory);
        assertEquals(List.of(List.of("1")), engine.doQuery("SELECT * FROM t").getRows());
    }

    /** Opens must be refused; if it succeeds by mistake, close it so @TempDir can clean up. */
    private RuntimeException assertRefused(FileIOProvider io) {
        return assertThrows(RuntimeException.class, () ->
                new QueryEngineImpl(dbDirectory, new NoOpEventEmitter(), new CatalogStore(dbDirectory.toPath(), io), io).close());
    }

    @Test
    @DisplayName("a second open is refused before it opens any file, and the first engine keeps working")
    void secondOpenIsRefusedBeforeTouchingAnyFile() {
        List<String> opened = new ArrayList<>();
        FileIOProvider recording = new FileIOProvider() {
            @Override
            public FileIO open(Path file) throws IOException {
                opened.add(file.getFileName().toString());
                return RandomAccessFileIO.PROVIDER.open(file);
            }

            @Override
            public Closeable lock(Path file) throws IOException {
                return RandomAccessFileIO.PROVIDER.lock(file);
            }
        };

        RuntimeException e = assertRefused(recording);

        assertTrue(e.getMessage().contains("already open"), e.getMessage());
        assertTrue(e.getMessage().contains(dbDirectory.toString()), "the error should name the database: " + e.getMessage());
        assertEquals(List.of(), opened, "files opened by the refused engine");
        assertNull(engine.doUpdate("INSERT INTO t (id) VALUES (2)").getErrorMessage());
        assertRefused(RandomAccessFileIO.PROVIDER); // the first refusal must not have released the lock
    }

    @Test
    @DisplayName("close releases the lock")
    void opensAfterClose() {
        close();
        assertOpensWithItsRow();
    }

    @Test
    @DisplayName("closing an engine twice does not release the next engine's lock")
    void doubleCloseKeepsTheNextLock() {
        QueryEngineImpl first = engine;
        close();
        assertOpensWithItsRow();

        first.close();

        RuntimeException e = assertRefused(RandomAccessFileIO.PROVIDER);
        // Without its own entry the JVM still refuses, but with a bare OverlappingFileLockException.
        assertTrue(String.valueOf(e.getMessage()).contains("already open"), "refused by the wrong check: " + e);
    }

    @Test
    @DisplayName("an open that fails on the catalog releases the lock")
    void opensAfterFailedCatalogLoad() throws IOException {
        close();
        Files.move(file("t.tbl"), file("moved"));
        assertRefused(RandomAccessFileIO.PROVIDER);
        Files.move(file("moved"), file("t.tbl"));

        assertOpensWithItsRow();
    }

    @Test
    @DisplayName("an open that fails on the log releases the lock and every file")
    void opensAfterFailedLogOpen() throws IOException {
        close();
        assertNull(withIndexOnT(), "CREATE INDEX");
        byte[] log = Files.readAllBytes(file("wal.log"));
        Files.write(file("wal.log"), recordOfUnknownType());
        assertRefused(RandomAccessFileIO.PROVIDER);
        Files.write(file("wal.log"), log);
        Files.move(file("t.tbl"), file("moved")); // fails on Windows while a handle is open
        Files.move(file("moved"), file("t.tbl"));

        assertOpensWithItsRow();
    }

    /** With an index, open reads t.tbl before it reaches the log, so it has a handle to release. */
    private String withIndexOnT() {
        QueryEngineImpl e = new QueryEngineImpl(dbDirectory);
        try {
            return e.doCreateIndex("CREATE INDEX idx ON t (id)").getErrorMessage();
        } finally {
            e.close();
        }
    }

    private static byte[] recordOfUnknownType() {
        byte[] bytes = WalCodec.encode(new Commit(1));
        bytes[8] = 99;
        CRC32C crc = new CRC32C();
        crc.update(bytes, 0, 4);
        crc.update(bytes, 8, bytes.length - 8);
        ByteBuffer.wrap(bytes).putInt(4, (int) crc.getValue());
        return bytes;
    }

    @Test
    @DisplayName("a lock held by another process refuses the open, and ends when that process is killed")
    void anotherProcessHoldsTheLock() throws Exception {
        close();
        String classpath = codeSource(RandomAccessFileIO.class) + File.pathSeparator + codeSource(LockHolder.class);
        Process other = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-cp", classpath, LockHolder.class.getName(), file("db.lock").toString())
                .redirectError(ProcessBuilder.Redirect.INHERIT)
                .start();
        try (BufferedReader out = other.inputReader()) {
            assertEquals("LOCKED", out.readLine(), "precondition: the other process holds the lock");

            RuntimeException e = assertRefused(RandomAccessFileIO.PROVIDER);
            assertTrue(e.getMessage().contains("already open"), e.getMessage());
        } finally {
            other.destroyForcibly().waitFor();
        }

        assertOpensWithItsRow();
    }

    private static String codeSource(Class<?> type) throws Exception {
        return Path.of(type.getProtectionDomain().getCodeSource().getLocation().toURI()).toString();
    }

    @Test
    @DisplayName("SimulatedDisk: one holder at a time, and a second close does not release the next holder")
    void simulatedDiskLock() throws IOException {
        SimulatedDisk disk = new SimulatedDisk();
        Path lockFile = tempDir.resolve("db.lock");
        try {
            Closeable held = disk.lock(lockFile);
            assertThrows(IOException.class, () -> disk.lock(lockFile));
            held.close();
            disk.lock(lockFile);
            held.close(); // a second close must not release the new holder's lock
            assertThrows(IOException.class, () -> disk.lock(lockFile));
        } finally {
            disk.crash();
        }
    }
}
