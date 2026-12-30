package lite.sqlite.cli;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.InputStream;
import java.io.PrintStream;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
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

    private File database() {
        return tempDir.resolve("database").toFile();
    }

    private void type(QueryEngineImpl engine, String input) {
        InputStream in = System.in;
        PrintStream out = System.out;
        ByteArrayOutputStream captured = new ByteArrayOutputStream();
        try {
            System.setIn(new ByteArrayInputStream(input.getBytes(StandardCharsets.UTF_8)));
            System.setOut(new PrintStream(captured, true, StandardCharsets.UTF_8));
            new ConsoleCLI(engine).start();
        } finally {
            System.setIn(in);
            System.setOut(out);
        }
        output = captured.toString(StandardCharsets.UTF_8);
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
    @DisplayName("An unterminated last statement runs at end of input; trailing blank lines do not")
    void endOfInput() {
        assertEquals(List.of("query:SELECT 1", "query:SELECT 2"), callsFor("SELECT 1;\nSELECT 2\n"));
        assertEquals(List.of("query:SELECT 1"), callsFor("SELECT 1;\n\n"));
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
