package lite.sqlite.cli.engineview;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;

import org.jline.terminal.Size;
import org.jline.terminal.impl.ExternalTerminal;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import lite.sqlite.cli.RecordingEngine;
import lite.sqlite.cli.SameInput;
import lite.sqlite.cli.engineview.ShellSession.Entry;
import lite.sqlite.events.api.EventEmitter;
import lite.sqlite.events.NoOpEventEmitter;
import lite.sqlite.server.queryengine.QueryEngineImpl;

/** The full-screen shell: what it runs, what it counts and what it shows of the engine's warnings. */
@DisplayName("Engine view input")
class ShellInputTest {

    private static final String CREATE = "CREATE TABLE t (id INTEGER, v VARCHAR(250));";

    @TempDir
    Path tempDir;

    private File database() {
        return tempDir.resolve("database").toFile();
    }

    private List<String> callsFor(String input) {
        RecordingEngine engine = new RecordingEngine(database());
        try {
            new ShellSession(engine).run(input);
            return engine.calls;
        } finally {
            engine.close();
        }
    }

    @Test
    @DisplayName("Splits and routes the same input as the plain shell")
    void sameAsPlainShell() {
        assertEquals(SameInput.CALLS, callsFor(SameInput.SCRIPT));
    }

    @Test
    @DisplayName("Nothing after exit or quit runs")
    void nothingAfterExit() {
        assertEquals(List.of(), callsFor("exit; DELETE FROM t"));
        assertEquals(List.of("query:SELECT 1"), callsFor("SELECT 1; -- bye\n QUIT; DELETE FROM t"));
        assertEquals(List.of(), callsFor(".quit; DELETE FROM t"));
    }

    @Test
    @DisplayName("Every changed page is counted, also beyond the 50 log records shown")
    void changedPages() {
        QueryEngineImpl engine = new QueryEngineImpl(database());
        try {
            ShellSession session = new ShellSession(engine);
            session.run(CREATE);
            for (int i = 0; i < 130; i++) {
                engine.doUpdate("INSERT INTO t (id, v) VALUES (" + i + ", '" + "x".repeat(200) + "')");
            }
            session.run("SELECT * FROM t");
            int pages = session.entries().get(session.entries().size() - 1).tablePages();
            assertTrue(pages >= 5, "the table must span several pages: " + pages);

            session.run("UPDATE t SET v = '" + "y".repeat(200) + "'");
            assertTrue(session.how().contains(" " + pages + " pages changed"), pages + " expected: " + session.how());
            assertEquals(50, session.snapshot().log().size());

            session.run("UPDATE t SET v = 'z' WHERE id = 0");
            assertTrue(session.how().contains(" 1 page changed"), session.how());
        } finally {
            engine.close();
        }
    }

    private String screen;
    private String afterScreen;

    /** Types {@code keys} into the full-screen shell and ends it. */
    private void type(EventEmitter emitter, String keys) {
        ByteArrayOutputStream drawn = new ByteArrayOutputStream();
        ByteArrayOutputStream errors = new ByteArrayOutputStream();
        PrintStream err = System.err;
        System.setErr(new PrintStream(errors, true, StandardCharsets.UTF_8));
        try {
            assertTimeoutPreemptively(Duration.ofSeconds(20), () -> {
                ExternalTerminal terminal = new ExternalTerminal("test", "xterm-256color",
                        new ByteArrayInputStream((keys + "\004").getBytes(StandardCharsets.UTF_8)), drawn,
                        StandardCharsets.UTF_8);
                terminal.setSize(new Size(70, 20));
                new EngineViewCLI(terminal, new QueryEngineImpl(database(), emitter), "database/", false).start();
            });
        } finally {
            System.setErr(err);
        }
        screen = drawn.toString(StandardCharsets.UTF_8);
        afterScreen = errors.toString(StandardCharsets.UTF_8);
    }

    @Test
    @DisplayName("An engine warning appears in the view and after it; expected stack traces do not")
    void warnings() {
        EventEmitter failing = event -> {
            throw new IOException("zzqzz");
        };
        type(failing, CREATE + "\rINSERT INTO t (id, v) VALUES (1, 'a');\r"
                + "INSERT INTO t (id, v) VALUES ('abc', 'b');\r");
        assertTrue(screen.contains("zzqzz"), "the view must show the warning");
        assertTrue(afterScreen.contains("Failed to emit mutation event: zzqzz"), afterScreen);
        assertFalse(afterScreen.contains("at lite."), afterScreen);
        assertFalse(afterScreen.contains("Exception"), afterScreen);
    }

    @Test
    @DisplayName("A pasted script keeps its line ends, so comments and strings stay as written")
    void pasteKeepsLineEnds() {
        String script = "-- it's a note\rINSERT INTO t (id, v) VALUES (1, 'a\rb'); -- done\r";
        type(new NoOpEventEmitter(), CREATE + "\r\033[200~" + script + "\033[201~\r");
        QueryEngineImpl reopened = new QueryEngineImpl(database());
        try {
            assertEquals(List.of(List.of("1", "a\nb")), reopened.doQuery("SELECT * FROM t").getRows());
        } finally {
            reopened.close();
        }
    }

    @Test
    @DisplayName("Lines that only belong to a stack trace are not warnings")
    void warningFilter() {
        String captured = """
                java.lang.IllegalStateException: index rebuild failed
                \tat lite.sqlite.Foo.bar(Foo.java:1)
                Caused by: java.io.IOException: write failed
                \t... 3 more
                [kafka] INFO org.apache.kafka.Producer - started
                WARNING: t.tbl has no catalog entry
                Index rebuild after abort failed for t: boom
                Warning: Failed to update index: boom
                """;
        assertEquals(List.of("WARNING: t.tbl has no catalog entry", "Index rebuild after abort failed for t: boom",
                "Warning: Failed to update index: boom"), EngineViewCLI.warningLines(captured));
    }
}
