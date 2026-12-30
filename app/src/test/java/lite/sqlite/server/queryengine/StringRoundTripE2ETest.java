package lite.sqlite.server.queryengine;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.TreeMap;
import java.util.stream.LongStream;
import java.util.stream.Stream;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.TestFactory;

/**
 * Spec 003 S2.1: any string written by INSERT or UPDATE is found by WHERE, on a column with an index
 * and on one without, and comes back unchanged, also after a reopen. The expected rows come from a
 * map in the test; the SQL spelling of each string is chosen by {@link #literal}, which knows only
 * MySQL's rules and nothing of the engine's decoder.
 */
@DisplayName("String round trip E2E")
class StringRoundTripE2ETest {

    private static final int MAX_CHARS = 200;
    private static final int MAX_BYTES = 255;

    private static final List<String> FIXED = List.of("", " ", "  pad  ", "'", "''", "'hi'", "\"dq\"", "\\",
            "a\\'b", "\\n", "\\%", "%_", "a;b", "-- no comment", "/* none */", "/*! none */", "WHERE id = 1",
            "know WHERE you go", "NULL", "line\nbreak", "tab\there", "\0\b\r\u001a", "é漢\uD83D\uDE00", "x", "X");

    private static final List<String> PIECES = List.of("'", "''", "\"", "\\", " ", "  ", ";", "--", "/*", "*/",
            "#", "(", ")", "%", "_", ",", "=", "`", "SELECT", "DELETE FROM t", "WHERE", "NULL", "\n", "\t", "\r",
            "\0", "\b", "\u001a", "é", "漢", "\uD83D\uDE00", "a", "b", "0", "n", "t", "Z");

    @TempDir
    Path tempDir;

    private Path dir;

    private QueryEngineImpl engine;

    /** Few enough that every row stays on one page: an UPDATE that outgrows a full page is refused. */
    private static final int ROWS = 48;

    @TestFactory
    @DisplayName("seeded random strings survive INSERT, UPDATE, WHERE and a reopen")
    Stream<DynamicTest> roundTrip() {
        return LongStream.rangeClosed(1, 6)
                .mapToObj(seed -> DynamicTest.dynamicTest("seed " + seed, () -> roundTrip(seed)));
    }

    private void roundTrip(long seed) {
        Random random = new Random(seed);
        Map<Integer, String> expected = new TreeMap<>();
        dir = tempDir.resolve("seed" + seed);
        open();
        try {
            ok("CREATE TABLE t (id INT, plain VARCHAR(200), keyed VARCHAR(200))");
            assertNull(engine.doCreateIndex("CREATE INDEX i ON t (keyed)").getErrorMessage());

            int id = 0;
            for (String value : FIXED) {
                insert(random, expected, id++, value);
            }
            while (id < ROWS) {
                insert(random, expected, id++, value(random));
            }
            for (int target = 0; target < id; target += 2) {
                // The first updates hand the fixed strings to other rows, so UPDATE sees each of them.
                String value = target / 2 < FIXED.size() ? FIXED.get(target / 2) : value(random);
                ok("UPDATE t SET plain = " + literal(random, value) + ", keyed = " + literal(random, value)
                        + " WHERE id = " + target);
                expected.put(target, value);
            }
            // WHERE on a string in the writing statements, on both columns.
            for (int target = 1; target < id; target += 6) {
                String column = target % 4 == 1 ? "plain" : "keyed";
                String old = expected.get(target);
                String value = value(random);
                ok("UPDATE t SET plain = " + literal(random, value) + ", keyed = " + literal(random, value)
                        + " WHERE " + column + " = " + literal(random, old));
                expected.replaceAll((key, current) -> current.equals(old) ? value : current);
            }
            for (int target = 3; target < id; target += 10) {
                String old = expected.get(target);
                if (old == null) {
                    continue;
                }
                ok("DELETE FROM t WHERE plain = " + literal(random, old));
                expected.values().removeIf(old::equals);
            }
            check(random, expected, "before the reopen");

            engine.close();
            open();
            check(random, expected, "after the reopen");
        } finally {
            engine.close();
        }
    }

    private void insert(Random random, Map<Integer, String> expected, int id, String value) {
        ok("INSERT INTO t (id, plain, keyed) VALUES (" + id + ", " + literal(random, value) + ", "
                + literal(random, value) + ")");
        expected.put(id, value);
    }

    private void check(Random random, Map<Integer, String> expected, String when) {
        Map<Integer, List<String>> stored = new TreeMap<>();
        for (List<String> row : rows("SELECT * FROM t")) {
            stored.put(Integer.parseInt(row.get(0)), List.of(row.get(1), row.get(2)));
        }
        Map<Integer, List<String>> wanted = new TreeMap<>();
        expected.forEach((id, value) -> wanted.put(id, List.of(value, value)));
        assertEquals(wanted, stored, "all rows " + when);

        List<Executable> lookups = new ArrayList<>();
        for (String value : expected.values().stream().distinct().toList()) {
            List<String> ids = expected.entrySet().stream().filter(e -> e.getValue().equals(value))
                    .map(e -> String.valueOf(e.getKey())).sorted().toList();
            for (String column : List.of("plain", "keyed")) {
                String sql = "SELECT id, " + column + " FROM t WHERE " + column + " = " + literal(random, value);
                lookups.add(() -> {
                    List<List<String>> found = rows(sql);
                    assertEquals(ids, found.stream().map(row -> row.get(0)).sorted().toList(), when + ": " + sql);
                    assertEquals(List.of(value), found.stream().map(row -> row.get(1)).distinct().toList(), sql);
                });
            }
        }
        assertAll(lookups);
    }

    private static String value(Random random) {
        while (true) {
            StringBuilder text = new StringBuilder();
            for (int i = random.nextInt(12); i > 0; i--) {
                text.append(PIECES.get(random.nextInt(PIECES.size())));
            }
            String value = text.toString();
            if (value.length() <= MAX_CHARS && value.getBytes(StandardCharsets.UTF_8).length <= MAX_BYTES) {
                return value;
            }
        }
    }

    /** One of the ways MySQL lets {@code value} be written between single quotes. */
    private static String literal(Random random, String value) {
        StringBuilder sql = new StringBuilder("'");
        value.codePoints().forEach(c -> {
            String raw = Character.toString(c);
            boolean escape = random.nextBoolean();
            switch (c) {
                case '\'' -> sql.append(escape ? "\\'" : "''");
                case '\\' -> sql.append("\\\\");
                case '"' -> sql.append(escape ? "\\\"" : raw);
                case '\0' -> sql.append(escape ? "\\0" : raw);
                case '\b' -> sql.append(escape ? "\\b" : raw);
                case '\n' -> sql.append(escape ? "\\n" : raw);
                case '\r' -> sql.append(escape ? "\\r" : raw);
                case '\t' -> sql.append(escape ? "\\t" : raw);
                case 0x1a -> sql.append(escape ? "\\Z" : raw);
                // Behind a backslash these would mean something else.
                case '0', 'b', 'n', 'r', 't', 'Z', '%', '_' -> sql.append(raw);
                default -> sql.append(escape ? "\\" + raw : raw);
            }
        });
        return sql.append('\'').toString();
    }

    private void open() {
        engine = new QueryEngineImpl(dir.toFile());
    }

    private void ok(String sql) {
        assertNull(engine.doUpdate(sql).getErrorMessage(), sql);
    }

    private List<List<String>> rows(String sql) {
        var result = engine.doQuery(sql);
        assertNull(result.getErrorMessage(), sql);
        return result.getRows();
    }
}
