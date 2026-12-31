package lite.sqlite.server.queryengine;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.IntPredicate;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.TestFactory;
import org.junit.jupiter.api.io.TempDir;

import lite.sqlite.cli.TableDto;
import lite.sqlite.server.storage.Block;
import lite.sqlite.server.storage.Page;
import lite.sqlite.server.storage.index.TableIndex;
import lite.sqlite.server.storage.record.Record;
import lite.sqlite.server.storage.table.RecordId;
import lite.sqlite.server.storage.table.Table;

/**
 * Spec 003 S3.4: seeded random INSERT, UPDATE and DELETE against a model, with reopens. The model
 * says which statements must fail; after every reopen the table and both indexes must agree with it.
 */
@DisplayName("Random changes on a unique index E2E")
class RandomUniqueIndexE2ETest {

    private static final int KEYS = 25;
    private static final int STATEMENTS = 240;
    private static final int REOPEN_EVERY = 48;
    private static final int S_LENGTH = 6;
    private static final String E_ACUTE = "\u00e9";
    private static final String EMOJI = "\ud83d\ude00";
    private static final List<String> SPECIAL = List.of("", "0", E_ACUTE, E_ACUTE.repeat(S_LENGTH),
            EMOJI.repeat(S_LENGTH), "abcdef", "a;'b", "\u65e5\u672c");

    private static final Pattern CANNOT_GROW = Pattern.compile("ERROR: Unable to update record at block (\\d+), slot \\d+");

    @TempDir
    Path tempDir;

    /** A row without its key: the model maps the unique k to it. */
    private record Row(String s, String pad) {
    }

    /** How often each kind of outcome happened, so that a run that tests nothing fails. */
    private static final class Seen {
        int changed;
        int duplicates;
        int tooLong;
        int missing;
    }

    @TestFactory
    @DisplayName("it always opens, and table and indexes hold exactly the model's rows")
    Stream<DynamicTest> randomChanges() {
        return Stream.iterate(0, seed -> seed + 1).limit(6)
                .map(seed -> DynamicTest.dynamicTest("seed " + seed, () -> run(seed)));
    }

    private void run(int seed) throws IOException {
        Path dir = tempDir.resolve("seed" + seed);
        boolean uniqueS = seed % 2 == 0;
        Random random = new Random(seed);
        TreeMap<Integer, Row> model = new TreeMap<>();
        Seen seen = new Seen();
        QueryEngineImpl engine = new QueryEngineImpl(dir.toFile());
        try {
            assertNull(engine.doUpdate("CREATE TABLE t (k INT, s VARCHAR(" + S_LENGTH + "), pad VARCHAR(255))")
                    .getErrorMessage());
            assertNull(engine.doCreateIndex("CREATE UNIQUE INDEX by_k ON t (k)").getErrorMessage());
            assertNull(engine.doCreateIndex("CREATE " + (uniqueS ? "UNIQUE " : "") + "INDEX by_s ON t (s)")
                    .getErrorMessage());

            for (int i = 1; i <= STATEMENTS; i++) {
                step(engine, random, model, uniqueS, seen, "seed " + seed + ", statement " + i);
                if (i % REOPEN_EVERY == 0) {
                    engine.close();
                    engine = new QueryEngineImpl(dir.toFile());
                    check(engine, model, "seed " + seed + ", reopen after " + i);
                }
            }
            check(engine, model, "seed " + seed + ", end");
        } finally {
            engine.close();
        }
        assertTrue(seen.changed > 50 && seen.duplicates > 10 && seen.tooLong > 5 && seen.missing > 0,
                "changed " + seen.changed + ", duplicates " + seen.duplicates + ", too long " + seen.tooLong
                        + ", missing column " + seen.missing);
    }

    /** One random statement, run on the engine and on the model. */
    private void step(QueryEngineImpl engine, Random random, TreeMap<Integer, Row> model, boolean uniqueS,
            Seen seen, String where) throws IOException {
        int key = random.nextInt(KEYS);
        int other = random.nextInt(KEYS);
        String s = string(random);
        String pad = pad(random);
        // What the model holds if the statement succeeds, as a list so that duplicates can be seen.
        List<Map.Entry<Integer, Row>> next = new ArrayList<>();
        boolean tooLong = false;
        boolean missing = false;
        String sql;
        switch (random.nextInt(10)) {
            case 0, 1, 2 -> {
                next.addAll(model.entrySet());
                if (random.nextInt(12) == 0) {
                    missing = true;
                    sql = "INSERT INTO t (k, s) VALUES (" + key + ", " + quote(s) + ")";
                } else {
                    sql = "INSERT INTO t (k, s, pad) VALUES (" + key + ", " + quote(s) + ", " + quote(pad) + ")";
                    tooLong = tooLong(s, S_LENGTH) || tooLong(pad, 255);
                    next.add(Map.entry(key, new Row(s, pad)));
                }
            }
            case 3 -> {
                sql = "UPDATE t SET s = " + quote(s) + " WHERE k = " + key;
                tooLong = tooLong(s, S_LENGTH);
                model.forEach((k, row) -> next.add(Map.entry(k, k == key ? new Row(s, row.pad()) : row)));
            }
            case 4 -> {
                sql = "UPDATE t SET k = " + other + " WHERE k = " + key;
                model.forEach((k, row) -> next.add(Map.entry(k == key ? other : k, row)));
            }
            case 5 -> { // makes rows grow and shrink
                sql = "UPDATE t SET pad = " + quote(pad) + " WHERE k < " + key;
                tooLong = tooLong(pad, 255);
                model.forEach((k, row) -> next.add(Map.entry(k, k < key ? new Row(row.s(), pad) : row)));
            }
            case 6 -> { // many rows, one value: a duplicate when s is unique and two rows match
                sql = "UPDATE t SET s = " + quote(s) + " WHERE k > " + key;
                tooLong = tooLong(s, S_LENGTH);
                model.forEach((k, row) -> next.add(Map.entry(k, k > key ? new Row(s, row.pad()) : row)));
            }
            case 7, 8 -> {
                String operator = List.of("=", "=", "=", "<", ">").get(random.nextInt(5));
                int bound = operator.equals("<") ? key / 3 : operator.equals(">") ? KEYS - key / 3 : key;
                sql = "DELETE FROM t WHERE k " + operator + " " + bound;
                IntPredicate deleted = switch (operator) {
                    case "<" -> k -> k < bound;
                    case ">" -> k -> k > bound;
                    default -> k -> k == bound;
                };
                model.forEach((k, row) -> {
                    if (!deleted.test(k)) {
                        next.add(Map.entry(k, row));
                    }
                });
            }
            default -> {
                sql = "DELETE FROM t WHERE s = " + quote(s);
                model.forEach((k, row) -> {
                    if (!row.s().equals(s)) {
                        next.add(Map.entry(k, row));
                    }
                });
            }
        }

        boolean duplicate = !missing && !tooLong && (next.stream().map(Map.Entry::getKey).distinct().count() < next.size()
                || uniqueS && next.stream().map(row -> row.getValue().s()).distinct().count() < next.size());
        String error = engine.doUpdate(sql).getErrorMessage();

        // The one failure the model cannot know: a row that grows on a full page (B16, deferred).
        Matcher refused = CANNOT_GROW.matcher(String.valueOf(error));
        if (refused.matches()) {
            int needed = bytesOfGrownRows(model, next);
            int free = freeBytes(engine, Integer.parseInt(refused.group(1)));
            assertTrue(needed > free, where + ": " + sql + " needs " + needed + " bytes, the page has " + free);
            assertRows(engine, model, where + ": " + sql + " -> " + error);
        } else if (missing || tooLong || duplicate) {
            assertNotNull(error, where + " must fail: " + sql);
            assertRows(engine, model, where + ": " + sql + " -> " + error);
            if (missing) {
                seen.missing++;
            } else if (tooLong) {
                seen.tooLong++;
            } else {
                assertTrue(error.contains("Duplicate key"), where + ": " + sql + " -> " + error);
                seen.duplicates++;
            }
        } else {
            assertNull(error, where + ": " + sql);
            model.clear();
            next.forEach(row -> model.put(row.getKey(), row.getValue()));
            seen.changed++;
        }
    }

    /** Stored size of the rows an UPDATE makes longer: each needs a new place on its page. 0 for other statements. */
    private static int bytesOfGrownRows(TreeMap<Integer, Row> model, List<Map.Entry<Integer, Row>> next) {
        if (next.size() != model.size()) {
            return 0;
        }
        int bytes = 0;
        int i = 0;
        for (Row before : model.values()) {
            Row after = next.get(i++).getValue();
            if (storedSize(after) > storedSize(before)) {
                bytes += storedSize(after);
            }
        }
        return bytes;
    }

    /** An INT takes 4 bytes, a string one length byte and its UTF-8 bytes. */
    private static int storedSize(Row row) {
        return 4 + 1 + row.s().getBytes(StandardCharsets.UTF_8).length + 1 + row.pad().getBytes(StandardCharsets.UTF_8).length;
    }

    /** The gap between the slots and the rows, read from the page itself: header 32 bytes, slot 8 bytes. */
    private static int freeBytes(QueryEngineImpl engine, int blockNumber) throws IOException {
        Block block = new Block("t.tbl", blockNumber);
        Page page = engine.bufferPoolForTest().pinBlock(block);
        try {
            return page.getInt(4) - 32 - 8 * page.getInt(0);
        } finally {
            engine.bufferPoolForTest().unpinBlock(block);
        }
    }

    private static String string(Random random) {
        if (random.nextInt(10) == 0) {
            return List.of("abcdefg", E_ACUTE.repeat(S_LENGTH + 1), EMOJI.repeat(S_LENGTH + 1)).get(random.nextInt(3));
        }
        if (random.nextInt(3) == 0) {
            return SPECIAL.get(random.nextInt(SPECIAL.size()));
        }
        StringBuilder s = new StringBuilder();
        for (int i = random.nextInt(S_LENGTH + 1); i > 0; i--) {
            s.append(List.of("a", E_ACUTE, EMOJI).get(random.nextInt(3)));
        }
        return s.toString();
    }

    private static String pad(Random random) {
        return "p".repeat(random.nextInt(20) == 0 ? 256 : random.nextInt(256));
    }

    private static boolean tooLong(String value, int length) {
        return value.codePointCount(0, value.length()) > length;
    }

    private static String quote(String value) {
        return "'" + value.replace("'", "''") + "'";
    }

    private static void assertRows(QueryEngineImpl engine, TreeMap<Integer, Row> model, String where) {
        assertEquals(expected(model, k -> true), select(engine, "SELECT * FROM t"), where);
    }

    private static List<List<String>> expected(TreeMap<Integer, Row> model, IntPredicate keys) {
        List<List<String>> rows = new ArrayList<>();
        model.forEach((k, row) -> {
            if (keys.test(k)) {
                rows.add(List.of(String.valueOf(k), row.s(), row.pad()));
            }
        });
        return rows;
    }

    /** The result rows ordered by k. */
    private static List<List<String>> select(QueryEngineImpl engine, String sql) {
        TableDto result = engine.doQuery(sql);
        assertNull(result.getErrorMessage(), sql);
        return result.getRows().stream()
                .sorted(Comparator.comparingInt((List<String> row) -> Integer.parseInt(row.get(0)))).toList();
    }

    /** The table, both indexes by themselves, and SELECTs that go through them. */
    @SuppressWarnings("unchecked")
    private static void check(QueryEngineImpl engine, TreeMap<Integer, Row> model, String where) throws IOException {
        assertRows(engine, model, where);
        Table table = engine.tableForTest("t");
        TableIndex<Integer> byK = (TableIndex<Integer>) table.findIndexForColumn("k");
        TableIndex<String> byS = (TableIndex<String>) table.findIndexForColumn("s");

        for (int key = -1; key <= KEYS; key++) {
            int k = key;
            RecordId rid = byK.search(k);
            if (model.containsKey(k)) {
                assertNotNull(rid, where + ": no index entry for " + k);
                assertEquals(new Record(new Object[] {k, model.get(k).s(), model.get(k).pad()}), table.getRecord(rid),
                        where);
            } else {
                assertNull(rid, where + ": entry for absent key " + k);
            }
            assertEquals(expected(model, other -> other == k), select(engine, "SELECT * FROM t WHERE k = " + k), where);
        }

        Set<String> strings = new HashSet<>(SPECIAL);
        model.values().forEach(row -> strings.add(row.s()));
        strings.add("absent");
        for (String s : strings) {
            List<List<String>> rows = expected(model, k -> model.get(k).s().equals(s));
            List<List<String>> indexed = new ArrayList<>();
            // A unique index is read with search, a plain one with searchAll, as SELECT does it.
            List<RecordId> rids = !byS.isUnique() ? byS.searchAll(s)
                    : byS.search(s) == null ? List.of() : List.of(byS.search(s));
            for (RecordId rid : rids) {
                Object[] values = table.getRecord(rid).getValues();
                indexed.add(List.of(values[0].toString(), values[1].toString(), values[2].toString()));
            }
            indexed.sort(Comparator.comparingInt(row -> Integer.parseInt(row.get(0))));
            assertEquals(rows, indexed, where + ": index entries for '" + s + "'");
            assertEquals(rows, select(engine, "SELECT * FROM t WHERE s = " + quote(s)), where);
        }
    }
}
