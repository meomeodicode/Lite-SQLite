package lite.sqlite.server.queryengine;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Map;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** S4.3 (B27): the log limit follows the heap, so a log can be reopened by the heap that wrote it. */
@DisplayName("Log limit and heap E2E")
class LogHeapLimitE2ETest {

    private static final int ROWS = 400;

    @TempDir
    Path tempDir;

    @Test
    @DisplayName("a log filled to its limit reopens with the same -Xmx; a smaller heap refuses and says how much it needs")
    void fillReopenAndRefuse() throws Exception {
        Path db = tempDir.resolve("db");

        String filled = child("64m", "fill", db);
        assertTrue(filled.contains("log is full"), filled);
        assertTrue(filled.contains("-Xmx"), "the message should say what raises the limit: " + filled);
        long limit = number(filled, "HEAP-EIGHTH (\\d+)");
        assertTrue(filled.contains("(" + limit + " bytes)"), "the limit is 1/8 of the heap, " + limit + ": " + filled);
        long size = Files.size(db.resolve("wal.log"));
        assertTrue(size <= limit && size > limit - 32_000, "log " + size + ", limit " + limit);

        assertTrue(child("64m", "open", db).contains("OPENED " + ROWS), "the same heap must reopen its own log");

        // A torn tail: a heap that opens the log would cut it, a heap that refuses must not.
        Files.write(db.resolve("wal.log"), new byte[] {1, 2, 3}, StandardOpenOption.APPEND);
        Map<String, byte[]> files = files(db);
        long logSize = Files.size(db.resolve("wal.log"));

        String refused = child("32m", "open", db);

        assertTrue(refused.contains("REFUSED"), refused);
        assertTrue(refused.contains("wal.log") && refused.contains(String.valueOf(logSize)), refused);
        Map<String, byte[]> after = files(db);
        assertEquals(files.keySet(), after.keySet(), "the refused open added or removed a file");
        files.forEach((name, bytes) -> assertArrayEquals(bytes, after.get(name), "the refused open changed " + name));
        long needed = number(refused, "-Xmx(\\d+)m");
        assertTrue(child(needed + "m", "open", db).contains("OPENED " + ROWS), "-Xmx" + needed + "m was said to be enough");
    }

    private static Map<String, byte[]> files(Path directory) throws IOException {
        Map<String, byte[]> contents = new TreeMap<>();
        try (Stream<Path> paths = Files.list(directory)) {
            for (Path path : paths.toList()) {
                contents.put(path.getFileName().toString(), Files.readAllBytes(path));
            }
        }
        return contents;
    }

    private static long number(String output, String pattern) {
        Matcher matcher = Pattern.compile(pattern).matcher(output);
        assertTrue(matcher.find(), output);
        return Long.parseLong(matcher.group(1));
    }

    private static String child(String heap, String command, Path db) throws IOException, InterruptedException {
        Path output = db.resolveSibling("child.out");
        Process process = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-Xmx" + heap, "-cp", System.getProperty("java.class.path"), Child.class.getName(), command, db.toString())
                .redirectErrorStream(true)
                .redirectOutput(output.toFile())
                .start();
        try {
            assertTrue(process.waitFor(90, java.util.concurrent.TimeUnit.SECONDS), "child did not finish");
        } finally {
            process.destroyForcibly();
        }
        String text = Files.readString(output, StandardCharsets.ISO_8859_1);
        assertEquals(0, process.exitValue(), text);
        return text;
    }

    /** A JVM with its own heap size. */
    public static final class Child {

        public static void main(String[] args) {
            File db = new File(args[1]);
            QueryEngineImpl engine;
            try {
                engine = new QueryEngineImpl(db);
            } catch (RuntimeException e) {
                System.out.println("REFUSED " + e.getMessage());
                return;
            }
            if (args[0].equals("open")) {
                System.out.println("OPENED " + engine.doQuery("SELECT * FROM t").getRows().size());
                engine.close();
                return;
            }
            // Empty strings and multi-row UPDATE: the smallest records, so the most objects per byte of log.
            ok(engine.doUpdate("CREATE TABLE t (a VARCHAR(5))").getErrorMessage());
            for (int i = 0; i < ROWS; i++) {
                ok(engine.doUpdate("INSERT INTO t (a) VALUES ('')").getErrorMessage());
            }
            String error = null;
            while (error == null) {
                error = engine.doUpdate("UPDATE t SET a = ''").getErrorMessage();
            }
            System.out.println("HEAP-EIGHTH " + Runtime.getRuntime().maxMemory() / 8);
            System.out.println(error);
            Runtime.getRuntime().halt(0); // no close: the next open has the whole log to recover from
        }

        private static void ok(String error) {
            if (error != null) {
                throw new IllegalStateException(error);
            }
        }
    }
}
