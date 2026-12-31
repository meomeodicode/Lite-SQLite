package lite.sqlite.cli.engineview;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.List;
import java.util.Random;
import java.util.stream.Collectors;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import lite.sqlite.cli.TableDto;
import lite.sqlite.cli.engineview.EngineViewScreen.Frame;
import lite.sqlite.cli.engineview.EngineViewScreen.Input;
import lite.sqlite.cli.engineview.ShellSession.Entry;
import lite.sqlite.cli.engineview.ShellSession.Tone;
import lite.sqlite.server.queryengine.EngineSnapshot;
import lite.sqlite.server.queryengine.EngineSnapshot.CachedPage;
import lite.sqlite.server.queryengine.EngineSnapshot.LogLine;
import lite.sqlite.server.queryengine.EngineSnapshot.PageRef;
import lite.sqlite.server.queryengine.QueryEngineImpl;

/** The engine view on the real engine: what it shows must match what the engine did. */
@DisplayName("Engine view")
class EngineViewTest {

    private static final int WIDTH = 120;
    private static final int HEIGHT = 34;
    private static final int ORDERS = 700;

    @TempDir
    Path tempDir;

    private QueryEngineImpl engine;
    private ShellSession session;

    @BeforeEach
    void setUp() {
        engine = new QueryEngineImpl(tempDir.resolve("database").toFile());
        DemoData.load(engine, ORDERS, percent -> { });
        engine.close();
        engine = new QueryEngineImpl(tempDir.resolve("database").toFile());
        session = new ShellSession(engine);
    }

    @AfterEach
    void tearDown() {
        engine.close();
    }

    private Entry run(String sql) {
        session.run(sql);
        return session.entries().get(session.entries().size() - 1);
    }

    private Frame draw(String typed, boolean panel, int width, int height) {
        return new EngineViewScreen().draw(session, new Input(typed, typed.length(), "hint", 0, panel, 0), "database/", width, height);
    }

    @Test
    @DisplayName("A scan reads every page of the table; an index lookup reads one and names the index")
    void scanAndIndexLookup() {
        long filePages = tempDir.resolve("database").resolve("orders.tbl").toFile().length() / 4096;

        Entry scan = run("SELECT * FROM orders WHERE item = 'Atlas'");
        assertEquals(3, scan.rows().size());
        assertTrue(scan.tablePages() > 1, "the sample table must be big enough to show a difference");
        assertTrue(scan.tablePages() >= filePages);
        assertEquals(scan.tablePages(), scan.pagesRead());
        assertNull(session.snapshot().access().index());
        assertTrue(session.how().contains("no index on item"), session.how());

        Entry lookup = run("SELECT * FROM orders WHERE id = 542");
        assertEquals(List.of(List.of("542", "3", "Rope")), lookup.rows());
        assertEquals(1, lookup.pagesRead());
        assertEquals("idx_orders_id", session.snapshot().access().index());
    }

    @Test
    @DisplayName("Row addresses are unique, and the lookup and the scan give the same address for a row")
    void rowAddresses() {
        TableDto all = engine.doQuery("SELECT id FROM orders");
        assertEquals(all.getRows().size(), new HashSet<>(all.getRowAddresses()).size());
        for (int id : new int[] {1, 307, ORDERS}) {
            int row = all.getRows().indexOf(List.of(String.valueOf(id)));
            assertEquals(List.of(all.getRowAddresses().get(row)),
                    engine.doQuery("SELECT id FROM orders WHERE id = " + id).getRowAddresses());
        }
    }

    @Test
    @DisplayName("An insert marks its page changed and shows its own insert and commit as the newest log lines")
    void insertShowsInLogAndMemory() {
        Entry entry = run("INSERT INTO students (id, name, grade) VALUES (7, 'Grace', 91)");
        assertEquals("1 row added", entry.note());
        assertEquals(Tone.GOOD, entry.tone());

        EngineSnapshot now = session.snapshot();
        List<LogLine> mine = now.log().stream().filter(LogLine::byLastStatement).toList();
        assertEquals(List.of("insert", "commit"), mine.stream().map(LogLine::action).toList());
        assertEquals(new PageRef("students", 0), mine.get(0).ref());
        assertTrue(now.cached().contains(new CachedPage(new PageRef("students", 0), true)));

        run("SELECT * FROM students");
        assertTrue(session.snapshot().log().stream().noneMatch(LogLine::byLastStatement), "a SELECT writes no log");
    }

    @Test
    @DisplayName("After a reopen the log still shows earlier records, none of them as the last statement's")
    void logSurvivesReopen() {
        run("INSERT INTO students (id, name, grade) VALUES (7, 'Grace', 91)");
        List<Long> before = session.snapshot().log().stream().map(LogLine::lsn).toList();
        engine.close();
        engine = new QueryEngineImpl(tempDir.resolve("database").toFile());
        session = new ShellSession(engine);

        assertEquals(before, session.snapshot().log().stream().map(LogLine::lsn).toList());
        assertTrue(session.snapshot().log().stream().noneMatch(LogLine::byLastStatement));
    }

    @Test
    @DisplayName("Tracing changes no result, no table file and no log byte (seeded)")
    void tracingIsInvisible() throws Exception {
        for (int seed = 0; seed < 3; seed++) {
            Path traced = tempDir.resolve("traced" + seed);
            Path plain = tempDir.resolve("plain" + seed);
            assertEquals(runWorkload(plain, seed, false), runWorkload(traced, seed, true), "seed " + seed);
            for (String file : List.of("t.tbl", "wal.log")) {
                assertEquals(-1, Files.mismatch(plain.resolve(file), traced.resolve(file)), file + ", seed " + seed);
            }
        }
    }

    private static String runWorkload(Path directory, int seed, boolean trace) {
        QueryEngineImpl engine = new QueryEngineImpl(directory.toFile());
        try {
            if (trace) {
                engine.startTracing();
            }
            StringBuilder results = new StringBuilder();
            assertNull(engine.doUpdate("CREATE TABLE t (id INTEGER, v VARCHAR(255))").getErrorMessage());
            Random random = new Random(seed);
            for (int i = 0; i < 150; i++) {
                int id = random.nextInt(60);
                TableDto result = switch (random.nextInt(5)) {
                    case 0 -> engine.doUpdate("DELETE FROM t WHERE id = " + id);
                    case 1 -> engine.doUpdate("UPDATE t SET v = '" + "u".repeat(random.nextInt(256)) + "' WHERE id = " + id);
                    case 2 -> engine.doQuery("SELECT * FROM t WHERE id = " + id);
                    default -> engine.doUpdate("INSERT INTO t (id, v) VALUES (" + id + ", '" + "x".repeat(random.nextInt(256)) + "')");
                };
                results.append(result.getRows()).append(result.getErrorMessage()).append('\n');
                if (trace) {
                    engine.snapshot();
                }
            }
            return results.toString();
        } finally {
            engine.close();
        }
    }

    @Test
    @DisplayName("Mistakes get a useful message and do not stop the shell")
    void mistakes() {
        assertEquals("No table named studnets. Did you mean students?", run("SELECT * FROM studnets").note());
        assertEquals(Tone.BAD, run("hello there").tone());
        assertTrue(run("SELECT nope FROM students").note().contains("no such column"));
        assertEquals(Tone.BAD, run("SELECT * FROM").tone());
        assertEquals("6 rows", run("SELECT * FROM students").note());
    }

    @Test
    @DisplayName("Several statements split at semicolons, not at one inside quotes")
    void split() {
        assertEquals(List.of("a 'x;y'", "b"), ShellSession.split("a 'x;y'; b;"));
        assertEquals(List.of(), ShellSession.split(" ; "));
    }

    @Test
    @DisplayName("The screen shows the row, its address, the pages read and the log")
    void screen() {
        run("SELECT * FROM orders WHERE id = 542");
        String screen = draw("", true, WIDTH, HEIGHT).canvas().plainText();
        for (String expected : List.of("page:slot", "542", "Rope", "read 1 of ", "Used index idx_orders_id",
                "of 50 frames", "commit", "database/ with 3 tables", "hide engine")) {
            assertTrue(screen.contains(expected), expected + " missing from\n" + screen);
        }
        assertFalse(draw("", false, WIDTH, HEIGHT).canvas().plainText().contains("of 50 frames"), "F2 hides the panel");
    }

    @Test
    @DisplayName("Every terminal size draws, and the cursor stays on the prompt row inside the screen")
    void anySize() {
        run("SELECT * FROM orders");
        run("SELECT * FROM students; hello; .help; .tables");
        String typed = "SELECT name FROM students WHERE name = '" + "é漢".repeat(60) + "'";
        for (int width = 20; width <= 200; width += 9) {
            for (int height = 8; height <= 60; height += 4) {
                for (String text : List.of("", typed)) {
                    Frame frame = draw(text, true, width, height);
                    assertTrue(frame.cursorX() >= 0 && frame.cursorX() < width, width + "x" + height);
                    assertEquals(height - 3, frame.cursorY());
                }
            }
        }
    }

    @Test
    @DisplayName("Typing one character sends a few bytes, and applying the change gives the full frame")
    void onlyChangesAreSent() {
        run("SELECT * FROM orders WHERE id = 542");
        EngineViewScreen screen = new EngineViewScreen();
        Canvas before = screen.draw(session, new Input("SELEC", 5, "", 0, true, 0), "database/", WIDTH, HEIGHT).canvas();
        assertEquals("", before.toAnsi(before));
        Canvas after = screen.draw(session, new Input("SELECT", 6, "", 0, true, 0), "database/", WIDTH, HEIGHT).canvas();
        String change = after.toAnsi(before);
        assertTrue(change.length() < 100, change.length() + " characters for one keystroke");
        assertTrue(after.toAnsi(null).length() > 50 * change.length());

        Random random = new Random(7);
        Canvas shown = randomCanvas(random);
        for (int i = 0; i < 50; i++) {
            Canvas next = randomCanvas(random);
            next.copy(shown, 0, random.nextInt(10), 0, 0);
            Terminal terminal = new Terminal(20, 10);
            terminal.apply(shown.toAnsi(null));
            terminal.apply(next.toAnsi(shown));
            Terminal expected = new Terminal(20, 10);
            expected.apply(next.toAnsi(null));
            assertEquals(expected.cells(), terminal.cells(), "step " + i);
            shown = next;
        }
    }

    @Test
    @DisplayName("The cat crosses the title, comes back and leaves the title as it was")
    void catRunsAcrossTheTitle() {
        EngineViewScreen screen = new EngineViewScreen();
        List<Canvas> frames = new java.util.ArrayList<>();
        for (int step = 0; step < 300; step++) {
            frames.add(screen.draw(session, new Input("", 0, "", 0, true, step), "database/", 130, 40).canvas());
        }
        int lap = 1;
        while (lap < 200 && !frames.get(lap).toAnsi(frames.get(0)).isEmpty()) {
            lap++;
        }
        assertTrue(lap < 200, "the cat must return to where it started");
        Canvas resting = frames.get(lap - 1);
        assertEquals("", resting.toAnsi(frames.get(lap - 10)), "a resting cat sends nothing");
        int widest = 0;
        for (int step = 1; step < lap; step++) {
            String change = frames.get(step).toAnsi(frames.get(step - 1));
            assertTrue(change.length() < 5000, change.length() + " characters at step " + step);
            var moves = java.util.regex.Pattern.compile("\033\\[(\\d+);(\\d+)H").matcher(change);
            while (moves.find()) {
                assertTrue(Integer.parseInt(moves.group(1)) <= Sprites.SMALL_CAT_HEIGHT, "only the header may change");
                widest = Math.max(widest, Integer.parseInt(moves.group(2)));
            }
        }
        assertTrue(widest > 95, "reached column " + widest);
    }

    @Test
    @DisplayName("The scroll bar appears only when results overflow, and pointing at it reaches both ends")
    void scrollBar() {
        assertEquals(null, draw("", true, WIDTH, HEIGHT).bar());
        run("SELECT * FROM orders");
        var bar = draw("", true, WIDTH, HEIGHT).bar();
        assertEquals(bar.maxScroll(), bar.scrollAt(bar.top()), "the top of the bar is the oldest line");
        assertEquals(0, bar.scrollAt(bar.top() + bar.height() - 1), "the bottom is the newest");
        assertTrue(bar.scrollAt(bar.top() + 5) > bar.scrollAt(bar.top() + 6));

        EngineViewScreen screen = new EngineViewScreen();
        for (int width : new int[] {WIDTH, 90}) { // with and without the engine panel
            Canvas newest = screen.draw(session, new Input("", 0, "", 0, true, 0), "", width, HEIGHT).canvas();
            Canvas oldest = screen.draw(session, new Input("", 0, "", Integer.MAX_VALUE, true, 0), "", width, HEIGHT).canvas();
            assertTrue(!oldest.toAnsi(newest).isEmpty());
        }
    }

    private static Canvas randomCanvas(Random random) {
        Canvas canvas = new Canvas(20, 10);
        for (int i = 0; i < 25; i++) {
            canvas.text(random.nextInt(9) * 2, random.nextInt(10), random.nextBoolean() ? "漢" : "ab",
                    random.nextInt(3), random.nextInt(3));
        }
        return canvas;
    }

    /** Just enough of a terminal to apply what the canvas sends. */
    private static final class Terminal {
        private final String[][] cells;

        Terminal(int width, int height) {
            cells = new String[height][width];
        }

        void apply(String output) {
            var parts = java.util.regex.Pattern.compile("\033\\[(\\d+);(\\d+)H|\033\\[(38|48);2;([\\d;]+)m|\033\\[0m|(.)").matcher(output);
            int x = 0;
            int y = 0;
            String fg = "";
            String bg = "";
            while (parts.find()) {
                if (parts.group(1) != null) {
                    y = Integer.parseInt(parts.group(1)) - 1;
                    x = Integer.parseInt(parts.group(2)) - 1;
                } else if ("38".equals(parts.group(3))) {
                    fg = parts.group(4);
                } else if ("48".equals(parts.group(3))) {
                    bg = parts.group(4);
                } else if (parts.group(5) != null) {
                    cells[y][x++] = parts.group(5) + fg + "/" + bg;
                    if (Canvas.widthOf(parts.group(5)) == 2) {
                        cells[y][x++] = "right half " + bg;
                    }
                }
            }
        }

        String cells() {
            return java.util.Arrays.deepToString(cells);
        }
    }

    @Test
    @DisplayName("Stored text cannot send control sequences to the terminal")
    void controlCharacters() {
        Canvas canvas = new Canvas(20, 1);
        canvas.text(0, 0, "a\033[2Jb\u009bc", Palette.INK);
        String withoutColours = canvas.toAnsi(null).replaceAll("\033\\[[0-9;]*[mH]", "");
        assertEquals(0, withoutColours.chars().filter(Character::isISOControl).count(), withoutColours);
        assertEquals("a·[2Jb·c", canvas.plainText().lines().collect(Collectors.joining()));
    }
}
