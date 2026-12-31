package lite.sqlite.server.queryengine;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** B04: what a row holds must not depend on the default charset of the JVM that wrote or reads it. */
@DisplayName("Default charset E2E")
class DefaultCharsetE2ETest {

    /** The last two become the same "?" in ISO-8859-1; the first fits in it, but with other bytes. */
    private static final List<String> VALUES = List.of("caf\u00e9", "\u4e00", "\u4e01");

    @TempDir
    Path tempDir;

    @Test
    @DisplayName("written by a JVM with another default charset: opens here, scan and index agree")
    void writtenElsewhere() throws Exception {
        Path db = tempDir.resolve("db");
        child("write", db);
        check(db);
    }

    @Test
    @DisplayName("written here: a JVM with another default charset opens it, scan and index agree")
    void readElsewhere() throws Exception {
        Path db = tempDir.resolve("db");
        write(db);
        child("check", db);
    }

    private static void write(Path db) {
        QueryEngineImpl engine = new QueryEngineImpl(db.toFile());
        try {
            ok(engine.doUpdate("CREATE TABLE t (v VARCHAR(20))").getErrorMessage());
            ok(engine.doCreateIndex("CREATE UNIQUE INDEX u ON t (v)").getErrorMessage());
            for (String value : VALUES) {
                ok(engine.doUpdate("INSERT INTO t (v) VALUES ('" + value + "')").getErrorMessage());
            }
        } finally {
            engine.close();
        }
    }

    private static void check(Path db) {
        QueryEngineImpl engine = new QueryEngineImpl(db.toFile());
        try {
            assertEquals(VALUES.stream().map(List::of).toList(), engine.doQuery("SELECT * FROM t").getRows());
            for (String value : VALUES) {
                assertEquals(List.of(List.of(value)), engine.doQuery("SELECT * FROM t WHERE v = '" + value + "'").getRows());
                assertNotNull(engine.doUpdate("INSERT INTO t (v) VALUES ('" + value + "')").getErrorMessage(), "a duplicate");
            }
        } finally {
            engine.close();
        }
    }

    private static void ok(String error) {
        if (error != null) {
            throw new IllegalStateException(error);
        }
    }

    private static void child(String command, Path db) throws IOException, InterruptedException {
        Path output = db.resolveSibling("child.out");
        Process process = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-Dfile.encoding=ISO-8859-1", "-cp", System.getProperty("java.class.path"), Child.class.getName(),
                command, db.toString())
                .redirectErrorStream(true)
                .redirectOutput(output.toFile())
                .start();
        try {
            assertTrue(process.waitFor(60, TimeUnit.SECONDS), "child did not finish");
        } finally {
            process.destroyForcibly();
        }
        String text = Files.readString(output, StandardCharsets.ISO_8859_1);
        assertEquals(0, process.exitValue(), text);
        assertFalse(text.contains("CHARSET UTF-8"), "the child must run with another default charset, or it tests nothing");
        assertTrue(text.contains("CHARSET"), text);
    }

    /** A JVM whose default charset is not UTF-8. */
    public static final class Child {

        public static void main(String[] args) {
            System.out.println("CHARSET " + Charset.defaultCharset());
            if (args[0].equals("write")) {
                write(Path.of(args[1]));
            } else {
                check(Path.of(args[1]));
            }
        }
    }
}
