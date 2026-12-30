package lite.sqlite.server.queryengine;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.BufferedReader;
import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import lite.sqlite.server.storage.io.RandomAccessFileIO;
import lite.sqlite.testing.LockHolder;

/** S4.5: a thread interrupt breaks no file, neither a table nor the log, and the flag stays set. */
@DisplayName("Interrupted thread E2E")
class InterruptE2ETest {

    @TempDir
    Path tempDir;

    @AfterEach
    void clearFlag() {
        Thread.interrupted();
    }

    @Test
    @DisplayName("open, insert, select, eviction and close on a thread that stays interrupted")
    void everythingWorksWhileInterrupted() throws Exception {
        Path db = tempDir.resolve("db");
        Files.createDirectories(db);
        Files.write(db.resolve("wide.tbl"), new byte[4096]); // an orphan CREATE TABLE has to read and reuse
        Thread.currentThread().interrupt();

        QueryEngineImpl engine = new QueryEngineImpl(db.toFile());
        String columns = IntStream.range(0, 15).mapToObj(i -> "c" + i + " VARCHAR(255)").collect(Collectors.joining(", "));
        ok(engine, "CREATE TABLE wide (id INTEGER, " + columns + ")");
        assertNull(engine.doCreateIndex("CREATE UNIQUE INDEX wide_id ON wide (id)").getErrorMessage());
        for (int id = 0; id < 60; id++) { // one row per page: more than the pool holds, so pages are evicted
            ok(engine, insert(id));
        }
        assertEquals(60, engine.doQuery("SELECT id FROM wide").getRows().size());
        assertEquals(1, engine.doQuery("SELECT id FROM wide WHERE id = 3").getRows().size());
        RuntimeException second = assertThrows(RuntimeException.class, () -> new QueryEngineImpl(db.toFile()));
        assertTrue(second.getMessage().contains("already open"), second.getMessage());
        assertTrue(Thread.interrupted(), "the engine swallowed the interrupt");
        assertTrue(anotherProcessIsRefused(db.resolve("db.lock")), "the operating system lock was dropped");
        Thread.currentThread().interrupt();
        engine.close();

        assertTrue(Thread.currentThread().isInterrupted(), "the engine swallowed the interrupt");
        Thread.interrupted();
        QueryEngineImpl reopened = new QueryEngineImpl(db.toFile());
        assertEquals(60, reopened.doQuery("SELECT id FROM wide").getRows().size());
        reopened.close();
    }

    /** The second open above is refused by a set in this JVM; only another process asks the operating system. */
    private static boolean anotherProcessIsRefused(Path lockFile) throws Exception {
        String classpath = codeSource(RandomAccessFileIO.class) + File.pathSeparator + codeSource(LockHolder.class);
        Process other = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-cp", classpath, LockHolder.class.getName(), lockFile.toString()).start();
        try (BufferedReader out = other.inputReader()) {
            return !"LOCKED".equals(out.readLine());
        } finally {
            other.destroyForcibly().waitFor();
        }
    }

    private static String codeSource(Class<?> type) throws Exception {
        return Path.of(type.getProtectionDomain().getCodeSource().getLocation().toURI()).toString();
    }

    @Test
    @DisplayName("an interrupt during one statement leaves the table and the log usable for the next")
    void laterStatementsWork() {
        Path db = tempDir.resolve("db");
        QueryEngineImpl engine = new QueryEngineImpl(db.toFile());
        ok(engine, "CREATE TABLE t (id INTEGER)");

        Thread.currentThread().interrupt();
        ok(engine, "INSERT INTO t (id) VALUES (1)");
        assertEquals(1, engine.doQuery("SELECT * FROM t").getRows().size());
        Thread.interrupted();

        ok(engine, "INSERT INTO t (id) VALUES (2)");
        assertEquals(2, engine.doQuery("SELECT * FROM t").getRows().size());
        engine.close();
    }

    private static String insert(int id) {
        String columns = IntStream.range(0, 15).mapToObj(i -> "c" + i).collect(Collectors.joining(", "));
        String value = "'" + "x".repeat(250) + "'";
        String values = IntStream.range(0, 15).mapToObj(i -> value).collect(Collectors.joining(", "));
        return "INSERT INTO wide (id, " + columns + ") VALUES (" + id + ", " + values + ")";
    }

    private static void ok(QueryEngineImpl engine, String sql) {
        assertNull(engine.doUpdate(sql).getErrorMessage(), sql.substring(0, Math.min(sql.length(), 60)));
    }
}
