package lite.sqlite.cli;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.PrintStream;
import java.io.SequenceInputStream;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import lite.sqlite.server.queryengine.QueryEngineImpl;

/** The plain shell, fed through System.in. */
@DisplayName("Plain shell")
class ConsoleCLITest {

    @TempDir
    Path tempDir;

    private String output;
    private String errors;

    private File database() {
        return tempDir.resolve("database").toFile();
    }

    private void type(QueryEngineImpl engine, String input) {
        type(engine, input, false);
    }

    private void type(QueryEngineImpl engine, String input, boolean demo) {
        type(engine, new ByteArrayInputStream(input.getBytes(StandardCharsets.UTF_8)), demo);
    }

    private void type(QueryEngineImpl engine, InputStream input, boolean demo) {
        InputStream in = System.in;
        PrintStream out = System.out;
        PrintStream err = System.err;
        ByteArrayOutputStream captured = new ByteArrayOutputStream();
        ByteArrayOutputStream capturedErrors = new ByteArrayOutputStream();
        try {
            System.setIn(input);
            System.setOut(new PrintStream(captured, true, StandardCharsets.UTF_8));
            System.setErr(new PrintStream(capturedErrors, true, StandardCharsets.UTF_8));
            new ConsoleCLI(engine, demo).start();
        } finally {
            System.setIn(in);
            System.setOut(out);
            System.setErr(err);
        }
        output = captured.toString(StandardCharsets.UTF_8);
        errors = capturedErrors.toString(StandardCharsets.UTF_8);
    }

    private List<String> callsFor(String input) {
        RecordingEngine engine = new RecordingEngine(database());
        type(engine, input);
        return engine.calls;
    }

    @Test
    @DisplayName("Splits outside quotes and comments, routes by statement kind, passes text unchanged")
    void splitsAndRoutes() {
        assertEquals(SameInput.CALLS, callsFor(SameInput.SCRIPT));
    }

    @Test
    @DisplayName("Nothing after exit or quit runs")
    void nothingAfterExit() {
        assertEquals(List.of(), callsFor("exit; DELETE FROM t;"));
        assertEquals(List.of("query:SELECT 1"), callsFor("SELECT 1; -- bye\n  QUIT ; DELETE FROM t;"));
        assertEquals(List.of(), callsFor("exit\nDELETE FROM t;"));
    }

    @Test
    @DisplayName(".learn and .next work without a semicolon, only in the demo, and blank lines run nothing")
    void lessons() {
        RecordingEngine demo = new RecordingEngine(database());
        type(demo, "\n\n.learn\n.learn 2\n.next\n.next;\n", true);
        assertEquals(List.of("query:SELECT * FROM orders WHERE item = 'Atlas'", "query:SELECT * FROM orders WHERE id = 542"), demo.calls);
        assertTrue(output.contains("Full scan or index"), output);

        RecordingEngine own = new RecordingEngine(database());
        type(own, ".learn 2\n.next\n", false);
        assertEquals(List.of(), own.calls);
        assertTrue(output.contains("--demo"), output);
    }

    @Test
    @DisplayName("A last statement without a semicolon does not run, and the shell says so")
    void endOfInput() {
        assertEquals(List.of("query:SELECT 1"), callsFor("SELECT 1;\nSELECT 2\n"));
        assertTrue(errors.contains("Not run") && errors.contains("SELECT 2"), errors);
        assertEquals(List.of("query:SELECT 1"), callsFor("SELECT 1;\nDELETE FROM t"));
        assertTrue(errors.contains("DELETE FROM t"), errors);

        assertEquals(List.of("query:SELECT 1"), callsFor("SELECT 1;\n\n-- done\n"));
        assertEquals("", errors, "nothing was left out");
        assertEquals(List.of("query:SELECT 1"), callsFor("SELECT 1;\nexit"));
        assertEquals("", errors, "exit needs no semicolon");
    }

    /** B41: the shell must not run the first line of a statement whose WHERE it could not read. */
    @Test
    @DisplayName("Input that ends or fails before WHERE changes no row and no log byte")
    void unfinishedWrite() throws IOException {
        InputStream broken = new InputStream() {
            @Override
            public int read() throws IOException {
                throw new IOException("test read fault");
            }
        };
        type(new QueryEngineImpl(database()), """
                CREATE TABLE t (id INTEGER, v VARCHAR(20));
                INSERT INTO t (id, v) VALUES (1, 'a');
                INSERT INTO t (id, v) VALUES (2, 'b');
                """);
        Path log = database().toPath().resolve("wal.log");
        byte[] before = Files.readAllBytes(log);

        for (String sql : List.of("DELETE FROM t\n", "UPDATE t SET v = 'z'\n")) {
            for (InputStream rest : List.of(broken, InputStream.nullInputStream())) {
                type(new QueryEngineImpl(database()),
                        new SequenceInputStream(new ByteArrayInputStream(sql.getBytes(StandardCharsets.UTF_8)), rest), false);
                assertTrue(errors.contains("Not run") && errors.contains(sql.strip()), errors);
                assertEquals(rest == broken, errors.contains("test read fault"), errors);
                assertArrayEquals(before, Files.readAllBytes(log), sql);
                QueryEngineImpl reopened = new QueryEngineImpl(database());
                try {
                    assertEquals(List.of(List.of("1", "a"), List.of("2", "b")), reopened.doQuery("SELECT * FROM t").getRows());
                } finally {
                    reopened.close();
                }
            }
        }
    }

    @Test
    @DisplayName("A semicolon in a string and a unique index with extra spaces work on the real engine")
    void realEngine() {
        type(new QueryEngineImpl(database()), """
                CREATE TABLE t (id INTEGER, v VARCHAR(20));
                INSERT INTO t (id, v) VALUES (1, 'a');
                INSERT INTO t (id, v) VALUES (2, 'b');
                UPDATE t SET v = 'x;y' WHERE id = 2;
                CREATE  UNIQUE   INDEX u ON t (id);
                INSERT INTO t (id, v) VALUES (1, 'dup');
                """);
        assertFalse(output.contains("Unknown"), output);
        QueryEngineImpl reopened = new QueryEngineImpl(database());
        try {
            assertEquals(List.of(List.of("1", "a"), List.of("2", "x;y")), reopened.doQuery("SELECT * FROM t").getRows());
        } finally {
            reopened.close();
        }
    }

    @Test
    @DisplayName("Results carry no DEBUG line")
    void noDebugLine() {
        PrintStream out = System.out;
        ByteArrayOutputStream captured = new ByteArrayOutputStream();
        try {
            System.setOut(new PrintStream(captured, true, StandardCharsets.UTF_8));
            new TablePrinter().print(new TableDto(List.of("id"), List.of(List.of("1"))));
        } finally {
            System.setOut(out);
        }
        assertFalse(captured.toString(StandardCharsets.UTF_8).contains("DEBUG"), captured.toString());
    }

    @Test
    @DisplayName("Input is decoded with the console's charset: code page 437 bytes arrive as typed")
    void consoleCharset() {
        Charset cp437 = Charset.forName("IBM437");
        String input = "CREATE TABLE t (v VARCHAR(20));\nINSERT INTO t (v) VALUES ('caf\u00e9 \u00fc');\n";
        PrintStream out = System.out;
        try {
            System.setOut(new PrintStream(new ByteArrayOutputStream()));
            new ConsoleCLI(new QueryEngineImpl(database()), new ByteArrayInputStream(input.getBytes(cp437)), cp437).start();
        } finally {
            System.setOut(out);
        }
        QueryEngineImpl reopened = new QueryEngineImpl(database());
        try {
            assertEquals(List.of(List.of("caf\u00e9 \u00fc")), reopened.doQuery("SELECT * FROM t").getRows());
        } finally {
            reopened.close();
        }
    }

    @Test
    @DisplayName("stdin.encoding wins, then the console's charset; a pipe without either is UTF-8")
    void charsetChoice() {
        Charset cp437 = Charset.forName("IBM437");
        assertEquals(cp437, ConsoleCLI.inputCharset(null, cp437));
        assertEquals(StandardCharsets.UTF_8, ConsoleCLI.inputCharset(null, null));
        assertEquals(Charset.forName("IBM850"), ConsoleCLI.inputCharset("IBM850", cp437));
    }
}
