package lite.sqlite.cli.engineview;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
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

import lite.sqlite.server.queryengine.QueryEngineImpl;

/** Real key sequences through a virtual terminal, checked by what the database holds afterwards. */
@DisplayName("Engine view keys")
class EngineViewKeysTest {

    private static final String CREATE = "CREATE TABLE t (id INTEGER, v VARCHAR(20));\r";
    private static final String QUIT = "\004";

    @TempDir
    Path tempDir;

    /** Types {@code keys} into the shell, then reopens the database and returns every row of t. */
    private List<List<String>> rowsAfter(String keys) {
        return rowsAfter(keys, new Size(60, 16)); // too small for the cat
    }

    private String output;

    private List<List<String>> rowsAfter(String keys, Size size) {
        File directory = tempDir.resolve("database").toFile();
        PrintStream errBefore = System.err;
        ByteArrayOutputStream screen = new ByteArrayOutputStream();
        assertTimeoutPreemptively(Duration.ofSeconds(20), () -> {
            ExternalTerminal terminal = new ExternalTerminal("test", "xterm-256color",
                    new ByteArrayInputStream(keys.getBytes(StandardCharsets.UTF_8)), screen, StandardCharsets.UTF_8);
            terminal.setSize(size);
            new EngineViewCLI(terminal, new QueryEngineImpl(directory), "database/", false).start();
        });
        assertEquals(errBefore, System.err, "System.err must be put back");
        assertTrue(screen.toString(StandardCharsets.UTF_8).contains("\033[?1049l"), "the normal screen must come back");
        output = screen.toString(StandardCharsets.UTF_8);
        QueryEngineImpl reopened = new QueryEngineImpl(directory);
        try {
            return reopened.doQuery("SELECT * FROM t").getRows();
        } finally {
            reopened.close();
        }
    }

    @Test
    @DisplayName("Typing, moving the cursor and deleting edit the statement that runs")
    void editing() {
        String typed = "INSERT INTO t (id, v) VALUES (1, 'ax');"
                + "\033[D\033[D\033[D" // left, to just after the x
                + "\177bé" // backspace over x
                + "\033[F\r"; // end, enter
        assertEquals(List.of(List.of("1", "abé")), rowsAfter(CREATE + typed + QUIT));
    }

    @Test
    @DisplayName("Up brings back the last statement; F2 and paging do not disturb it")
    void history() {
        String insert = "INSERT INTO t (id, v) VALUES (1, 'a');\r";
        assertEquals(2, rowsAfter(CREATE + insert + "\033OQ\033[5~\033[6~\033[A\r" + QUIT).size());
    }

    @Test
    @DisplayName("A pasted script runs only on Enter, all its statements in order")
    void paste() {
        String script = "INSERT INTO t (id, v)\r\n  VALUES (1, 'a;b');\nINSERT INTO t (id, v) VALUES (2, 'c');\n";
        assertEquals(List.of(List.of("1", "a;b"), List.of("2", "c")),
                rowsAfter(CREATE + "\033[200~" + script + "\033[201~\r" + QUIT));
    }

    @Test
    @DisplayName("Keys typed while the cat runs all arrive, and the shell still ends with its input")
    void typingWhileTheCatRuns() {
        String insert = "INSERT INTO t (id, v) VALUES (1, 'a');\r";
        assertEquals(2, rowsAfter(CREATE + insert + "\033[A\r", new Size(140, 45)).size());
    }

    /** What a terminal sends for a mouse event at a zero-based place. */
    private static String mouse(int button, int x, int y) {
        return "\033[M" + (char) (32 + button) + (char) (33 + x) + (char) (33 + y);
    }

    /** Only changed cells are sent, so "scroll" becoming "scrolled" on the last row arrives as "ed". */
    private boolean footerSaysScrolled() {
        return java.util.regex.Pattern.compile("\033\\[16;\\d+H(\033\\[[\\d;]+m)*ed").matcher(output).find();
    }

    @Test
    @DisplayName("The wheel scrolls up and back without touching the statement being typed")
    void wheel() {
        String many = "SELECT * FROM t;\r".repeat(12);
        String half = "INSERT INTO t (id, v) ";
        rowsAfter(CREATE + many + half + QUIT);
        assertTrue(!footerSaysScrolled());

        String up = mouse(64, 5, 5).repeat(2);
        assertEquals(1, rowsAfter("DELETE FROM t WHERE id = 1;\r" + many + half + up + "VALUES (1, 'a');\r" + QUIT).size());
        assertTrue(footerSaysScrolled(), "the wheel must scroll");

        String down = mouse(65, 5, 5).repeat(4);
        assertEquals(2, rowsAfter(many + half + up + down + mouse(0, 58, 4) + mouse(32, 58, 6) + mouse(3, 58, 6) + "VALUES (2, 'b');\r" + QUIT).size());
    }

    @Test
    @DisplayName("The shell ends cleanly when its input ends")
    void inputEnds() {
        assertEquals(List.of(), rowsAfter(CREATE));
    }
}
