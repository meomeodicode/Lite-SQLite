package lite.sqlite.cli.engineview;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import org.jline.terminal.Size;
import org.jline.terminal.impl.ExternalTerminal;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;
import org.junit.jupiter.api.io.TempDir;

import lite.sqlite.cli.Lessons;
import lite.sqlite.cli.Lessons.Step;
import lite.sqlite.cli.RowAddress;
import lite.sqlite.cli.SqlInput;
import lite.sqlite.cli.TableDto;
import lite.sqlite.cli.engineview.ShellSession.Entry;
import lite.sqlite.cli.engineview.ShellSession.Tone;
import lite.sqlite.server.queryengine.EngineSnapshot;
import lite.sqlite.server.queryengine.QueryEngineImpl;

/** The suggested statements on the real demo database: they run as promised, and their notes are true. */
@DisplayName("Lessons")
class LessonsTest {

    @TempDir
    static Path sample;
    @TempDir
    Path tempDir;

    private QueryEngineImpl engine;
    private ShellSession session;

    @BeforeAll
    static void loadSample() {
        QueryEngineImpl loader = new QueryEngineImpl(sample.resolve("database").toFile());
        DemoData.load(loader, DemoData.ORDERS, percent -> { });
        loader.close();
    }

    @BeforeEach
    void setUp() throws IOException {
        open("database");
    }

    @AfterEach
    void tearDown() {
        engine.close();
    }

    /** A fresh copy of the demo database. */
    private File copy(String name) throws IOException {
        Path target = Files.createDirectories(tempDir.resolve(name));
        try (Stream<Path> files = Files.list(sample.resolve("database"))) {
            for (Path file : files.toList()) {
                Files.copy(file, target.resolve(file.getFileName()));
            }
        }
        return target.toFile();
    }

    private void open(String name) throws IOException {
        engine = new QueryEngineImpl(copy(name));
        session = new ShellSession(engine, true);
    }

    private static void runStep(QueryEngineImpl engine, Step step) {
        List<String> statements = SqlInput.split(step.sql());
        for (String sql : statements) {
            TableDto result = SqlInput.run(engine, sql);
            assertEquals(step.refused(), result.getErrorMessage() != null, sql + " -> " + result.getErrorMessage());
            assertTrue(result.getRows() == null || result.getRows().size() <= 8, "short enough to read: " + sql);
        }
    }

    @Test
    @DisplayName("all lessons in a row: each statement works, or is refused where the lesson says so")
    void allInOrder() {
        Lessons.ALL.forEach(lesson -> lesson.steps().forEach(step -> runStep(engine, step)));
    }

    @TestFactory
    @DisplayName("each lesson works on its own in a fresh demo database")
    Stream<DynamicTest> eachAlone() {
        return IntStream.range(0, Lessons.ALL.size()).mapToObj(i -> DynamicTest.dynamicTest(Lessons.ALL.get(i).title(), () -> {
            QueryEngineImpl fresh = new QueryEngineImpl(copy("lesson" + i));
            try {
                Lessons.ALL.get(i).steps().forEach(step -> runStep(fresh, step));
            } finally {
                fresh.close();
            }
        }));
    }

    /** Starts a lesson by title, so that the tests do not depend on the order. */
    private void learn(String title) {
        int number = 1 + Lessons.ALL.stream().map(Lessons.Lesson::title).toList().indexOf(title);
        session.run(".learn " + number);
    }

    /** Runs the suggested step and returns its last statement's result, without the note below it. */
    private Entry next() {
        session.runSuggestion();
        List<Entry> entries = session.entries();
        assertTrue(entries.get(entries.size() - 1).sql().startsWith("-- "), "the note comes last");
        return entries.get(entries.size() - 2);
    }

    private long logged(String action) {
        return session.snapshot().log().stream()
                .filter(line -> line.byLastStatement() && line.action().equalsIgnoreCase(action)).count();
    }

    /** A lesson can change what a later one shows: an index from lesson 2 turned lesson 3's scan into a lookup. */
    @Test
    @DisplayName("the notes are also true when the lessons run in order on one database")
    void notesInOrder() throws IOException {
        readRows();
        scanOrIndex();
        pagesInMemory();
        moreThanThePoolHolds();
        writesAndTheLog();
        allOrNothing();
        joinByHand();
        insideAPage();
        typesAndLimits();
    }

    @Test
    @DisplayName("Read rows: what the notes say about the rows")
    void readRows() {
        learn("Read rows");
        assertEquals(6, next().rows().size());
        assertEquals(List.of("Bob", "Dara", "Fay"), next().rows().stream().map(row -> row.get(0)).toList());
        assertEquals(List.of(), next().rows());
    }

    @Test
    @DisplayName("Full scan or index: pages read before and after the index")
    void scanOrIndex() {
        learn("Full scan or index");
        Entry scan = next();
        assertEquals(3, scan.rows().size());
        assertTrue(scan.tablePages() > 3, "pages: " + scan.tablePages());
        assertEquals(scan.tablePages(), scan.pagesRead());
        assertEquals(1, next().pagesRead());
        next();
        Entry indexed = next();
        assertEquals(Set.copyOf(scan.rows()), Set.copyOf(indexed.rows()));
        assertNotEquals(scan.rows(), indexed.rows(), "the note says the order changed");
        assertTrue(indexed.pagesRead() < scan.pagesRead());
        Entry range = next();
        assertEquals(5, range.rows().size());
        assertEquals(range.tablePages(), range.pagesRead());
    }

    @Test
    @DisplayName("Pages in memory: 50 frames, the scanned pages stay, a write leaves a dirty page")
    void pagesInMemory() {
        learn("Pages in memory");
        Entry scan = next();
        assertEquals(0, scan.rows().size());
        assertEquals(scan.tablePages(), scan.pagesRead(), "the note says it scans");
        assertEquals(50, session.snapshot().capacity());
        assertEquals(50, session.snapshot().cached().size(), "full already after opening");
        assertTrue(session.snapshot().cached().stream().filter(p -> p.ref().table().equals("orders")).count() >= scan.tablePages());
        next();
        assertFalse(session.snapshot().cached().stream().anyMatch(EngineSnapshot.CachedPage::dirty));
        next();
        assertTrue(session.snapshot().cached().stream().anyMatch(p -> p.dirty() && p.ref().table().equals("students")));
    }

    @Test
    @DisplayName("Pages in memory: scanning books pushes out no page used twice, and books cannot be deleted at once")
    void moreThanThePoolHolds() throws IOException {
        Path students = tempDir.resolve("database/students.tbl");
        byte[] before = Files.readAllBytes(students);
        learn("Pages in memory");
        int ordersPages = next().tablePages();
        next();
        next();

        Entry scan = next();
        assertEquals(List.of(List.of("Book 900")), scan.rows());
        assertTrue(scan.tablePages() > 50, "pages: " + scan.tablePages());
        assertEquals(scan.tablePages(), scan.pagesRead());
        assertEquals(50, session.snapshot().cached().size(), "every frame is taken");
        assertEquals(ordersPages, session.snapshot().cached().stream().filter(p -> p.ref().table().equals("orders")).count(),
                "the pages of orders were used twice, so the scan leaves them");
        assertTrue(session.snapshot().cached().stream().anyMatch(p -> p.dirty() && p.ref().table().equals("students")));
        assertEquals(-1, java.util.Arrays.mismatch(before, Files.readAllBytes(students)), "students.tbl written too early");

        Entry delete = next();
        assertEquals(Tone.BAD, delete.tone());
        assertTrue(delete.note().contains("50 frames"), delete.note());
        assertEquals(List.of(List.of("Book 1")), next().rows());
        assertEquals(DemoData.BOOKS, engine.doQuery("SELECT id FROM books").getRows().size(), "no row is lost");
        assertNull(engine.doUpdate("DELETE FROM books WHERE id < 300").getErrorMessage(), "deleting in parts works");
    }

    @Test
    @DisplayName("Writes and the log: records and commits per statement, and the table file stays as it was")
    void writesAndTheLog() throws IOException {
        Path file = tempDir.resolve("database/students.tbl");
        byte[] before = Files.readAllBytes(file);
        learn("Writes and the log");
        next();
        assertEquals(List.of(1L, 1L), List.of(logged("insert"), logged("commit")));
        assertEquals(-1, java.util.Arrays.mismatch(before, Files.readAllBytes(file)), "students.tbl changed");
        next();
        assertEquals(List.of(3L, 1L), List.of(logged("update"), logged("commit")));
    }

    @Test
    @DisplayName("All or nothing: after two refused statements the ids are still 1 and 2")
    void allOrNothing() {
        learn("All or nothing");
        for (int step = 0; step < 2; step++) { // without the table, the index and the rows the rest means nothing
            Entry setUp = next();
            assertEquals(Tone.GOOD, setUp.tone(), setUp.sql() + " -> " + setUp.note());
        }
        assertEquals(Tone.BAD, next().tone());
        assertEquals(Tone.BAD, next().tone());
        assertEquals(List.of(List.of("1", "Ann"), List.of("2", "Ben")), next().rows());
    }

    @Test
    @DisplayName("Join by hand: order 542 leads to student 3")
    void joinByHand() {
        learn("Join by hand");
        assertEquals(List.of(List.of("3")), next().rows());
        assertEquals(List.of(List.of("Chi")), next().rows());
    }

    @Test
    @DisplayName("Inside a page: rows 1 and 3 keep slots 0 and 2")
    void insideAPage() {
        learn("Inside a page");
        next();
        next();
        next();
        Entry rows = next();
        assertEquals(List.of("1", "3"), rows.rows().stream().map(row -> row.get(0)).toList());
        assertEquals(List.of(new RowAddress(0, 0), new RowAddress(0, 2)), rows.addresses());
    }

    @Test
    @DisplayName("Types and limits: the doubled quote is stored as one")
    void typesAndLimits() {
        learn("Types and limits");
        next();
        session.run("SELECT word FROM words");
        assertEquals(List.of(List.of("it's")), session.entries().get(session.entries().size() - 1).rows());
    }

    @Test
    @DisplayName(".learn lists every lesson and jumps to one; a wrong number says so; the end has no suggestion")
    void learnCommand() {
        session.run(".learn");
        Entry list = session.entries().get(session.entries().size() - 1);
        assertEquals(Lessons.ALL.size(), list.rows().size());
        session.run(".learn 99");
        assertEquals(Tone.BAD, session.entries().get(session.entries().size() - 1).tone());
        assertEquals("SELECT * FROM students;", session.suggestion());

        session.run(".learn " + Lessons.ALL.size());
        for (int i = 0; i < Lessons.ALL.get(Lessons.ALL.size() - 1).steps().size(); i++) {
            next();
        }
        assertNull(session.suggestion());
        int entries = session.entries().size();
        session.runSuggestion();
        assertEquals(entries, session.entries().size(), "nothing left to run");
    }

    @Test
    @DisplayName("outside --demo nothing is suggested, and .learn runs nothing on your tables")
    void ownDatabase() {
        ShellSession own = new ShellSession(engine);
        assertNull(own.suggestion());
        own.runSuggestion();
        own.run(".learn 2; .next");
        assertTrue(own.entries().stream().allMatch(e -> e.note().contains("--demo")), own.entries().toString());
    }

    @Test
    @DisplayName("Enter at the empty prompt runs the suggestion and Up brings it back; typed SQL still runs")
    void enterRunsTheSuggestion() throws IOException {
        File directory = copy("keys");
        String keys = ".learn 4\r" + "\r" // adds Grace
                + "\033[A\r" // the same again
                + "INSERT INTO students (id, name, grade) VALUES (70, 'Hal', 60);\r" + "\004";
        assertTimeoutPreemptively(Duration.ofSeconds(20), () -> {
            ExternalTerminal terminal = new ExternalTerminal("test", "xterm-256color",
                    new ByteArrayInputStream(keys.getBytes(StandardCharsets.UTF_8)), new ByteArrayOutputStream(), StandardCharsets.UTF_8);
            terminal.setSize(new Size(60, 16));
            new EngineViewCLI(terminal, new QueryEngineImpl(directory), "demo", true).start();
        });
        QueryEngineImpl reopened = new QueryEngineImpl(directory);
        try {
            assertEquals(2, reopened.doQuery("SELECT * FROM students WHERE name = 'Grace'").getRows().size());
            assertEquals(1, reopened.doQuery("SELECT * FROM students WHERE name = 'Hal'").getRows().size());
        } finally {
            reopened.close();
        }
    }
}
