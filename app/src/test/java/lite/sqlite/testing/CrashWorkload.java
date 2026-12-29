package lite.sqlite.testing;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.TreeMap;
import java.util.function.Predicate;

/**
 * Random statements on one table, with a plain in-memory model that knows the rows each one should
 * leave (T046). The same seed gives the same statements.
 *
 * <p>The table is {@code t(id, grp, p0 .. p6)}: {@code id} has a unique index, {@code grp} a non-unique
 * one with few distinct values. A row takes 0.1 to 1.8 KB, so pages fill up and free up often.
 */
public final class CrashWorkload {

    public static final int GROUPS = 8;
    private static final int PADS = 7;

    public enum Expect {
        OK,
        /** A duplicate id: the statement must fail and change nothing. */
        DUPLICATE,
        /** A row that grows may not fit its page any more, which the engine refuses; the model cannot know. */
        OK_OR_ROW_TOO_LARGE
    }

    /** {@code after} holds the rows if the statement succeeds; for DUPLICATE, the rows it must leave. */
    public record Statement(String sql, Expect expect, boolean insertsNewRow, List<List<String>> after) {}

    private final Random random;
    private TreeMap<Integer, List<String>> rows = new TreeMap<>();
    private TreeMap<Integer, List<String>> next;
    private int nextId = 1;

    public CrashWorkload(long seed) {
        this.random = new Random(seed);
    }

    /** Same statements to come as a workload with this seed, on top of the rows of {@code loaded}. */
    public CrashWorkload(long seed, CrashWorkload loaded) {
        this(seed);
        this.rows = new TreeMap<>(loaded.rows);
        this.nextId = loaded.nextId;
    }

    public static String createTable() {
        StringBuilder sql = new StringBuilder("CREATE TABLE t (id INTEGER, grp INTEGER");
        for (int i = 0; i < PADS; i++) {
            sql.append(", p").append(i).append(" VARCHAR(255)");
        }
        return sql.append(")").toString();
    }

    public static List<String> createIndexes() {
        return List.of("CREATE UNIQUE INDEX idx_id ON t (id)", "CREATE INDEX idx_grp ON t (grp)");
    }

    /** The rows after every statement confirmed so far, ordered by id. */
    public List<List<String>> rows() {
        return List.copyOf(rows.values());
    }

    /** The statement last returned by {@link #next} succeeded: its rows are now the current ones. */
    public void confirm() {
        rows = next;
    }

    /** A large row that needs about half a page, to fill a table quickly. */
    public Statement load() {
        next = new TreeMap<>(rows);
        return insert(230, 250);
    }

    public Statement next() {
        next = new TreeMap<>(rows);
        int kind = rows.isEmpty() ? 0 : random.nextInt(100);
        if (kind < 40) {
            return insert(1, 250);
        }
        if (kind < 48) {
            return new Statement(insertSql(row(anyId(), 1, 250)), Expect.DUPLICATE, false, rows());
        }
        if (kind < 60) {
            int id = anyId();
            String pad = text(1, 250);
            return change("UPDATE t SET p0 = '" + pad + "' WHERE id = " + id, idIs(id), 2, pad);
        }
        if (kind < 70) {
            int group = random.nextInt(GROUPS);
            String pad = text(1, 250);
            return change("UPDATE t SET p1 = '" + pad + "' WHERE grp = " + group, groupIs(group), 3, pad);
        }
        if (kind < 75) {
            int id = anyId();
            String group = String.valueOf(random.nextInt(GROUPS));
            return change("UPDATE t SET grp = " + group + " WHERE id = " + id, idIs(id), 1, group);
        }
        if (kind < 85) {
            return changeIds();
        }
        if (kind < 95) {
            int id = anyId();
            return delete("id = " + id, idIs(id));
        }
        if (kind < 98) {
            int limit = anyId();
            int lowest = rows.headMap(limit).size();
            return lowest <= 10 ? delete("id < " + limit, row -> Integer.parseInt(row.get(0)) < limit)
                    : delete("id = " + limit, idIs(limit));
        }
        int group = random.nextInt(GROUPS);
        return delete("grp = " + group, groupIs(group));
    }

    private Statement insert(int minPad, int maxPad) {
        List<String> row = row(nextId++, minPad, maxPad);
        next.put(Integer.parseInt(row.get(0)), row);
        return new Statement(insertSql(row), Expect.OK, true, List.copyOf(next.values()));
    }

    /** Sets one id on a whole group: fails once two rows would share it, after rows were already changed. */
    private Statement changeIds() {
        int group = random.nextInt(GROUPS);
        int id = random.nextBoolean() ? anyId() : nextId++;
        List<List<String>> matching = rows.values().stream().filter(groupIs(group)).toList();
        String sql = "UPDATE t SET id = " + id + " WHERE grp = " + group;
        boolean takenByAnother = rows.containsKey(id) && !groupIs(group).test(rows.get(id));
        if (matching.size() > 1 || matching.size() == 1 && takenByAnother) {
            return new Statement(sql, Expect.DUPLICATE, false, rows());
        }
        for (List<String> row : matching) {
            next.remove(Integer.parseInt(row.get(0)));
            next.put(id, with(row, 0, String.valueOf(id)));
        }
        return new Statement(sql, Expect.OK, false, List.copyOf(next.values()));
    }

    private Statement change(String sql, Predicate<List<String>> matches, int column, String value) {
        // The generated pads are ASCII and the integer columns have fixed width.
        boolean grows = column >= 2 && rows.values().stream()
                .anyMatch(row -> matches.test(row) && value.length() > row.get(column).length());
        next.replaceAll((id, row) -> matches.test(row) ? with(row, column, value) : row);
        return new Statement(sql, grows ? Expect.OK_OR_ROW_TOO_LARGE : Expect.OK, false, List.copyOf(next.values()));
    }

    private Statement delete(String where, Predicate<List<String>> matches) {
        next.values().removeIf(matches);
        return new Statement("DELETE FROM t WHERE " + where, Expect.OK, false, List.copyOf(next.values()));
    }

    private static Predicate<List<String>> idIs(int id) {
        return row -> row.get(0).equals(String.valueOf(id));
    }

    private static Predicate<List<String>> groupIs(int group) {
        return row -> row.get(1).equals(String.valueOf(group));
    }

    private static List<String> with(List<String> row, int column, String value) {
        List<String> changed = new ArrayList<>(row);
        changed.set(column, value);
        return List.copyOf(changed);
    }

    private int anyId() {
        Collection<Integer> ids = rows.keySet();
        return ids.stream().skip(random.nextInt(ids.size())).findFirst().orElseThrow();
    }

    private List<String> row(int id, int minPad, int maxPad) {
        List<String> row = new ArrayList<>(List.of(String.valueOf(id), String.valueOf(random.nextInt(GROUPS))));
        for (int i = 0; i < PADS; i++) {
            row.add(text(minPad, maxPad));
        }
        return List.copyOf(row);
    }

    /** One letter repeated: easy to read in a failure, and different enough to notice a stale row. */
    private String text(int min, int max) {
        return String.valueOf((char) ('a' + random.nextInt(26))).repeat(min + random.nextInt(max - min + 1));
    }

    private static String insertSql(List<String> row) {
        StringBuilder columns = new StringBuilder("id, grp");
        StringBuilder values = new StringBuilder(row.get(0) + ", " + row.get(1));
        for (int i = 0; i < PADS; i++) {
            columns.append(", p").append(i);
            values.append(", '").append(row.get(i + 2)).append("'");
        }
        return "INSERT INTO t (" + columns + ") VALUES (" + values + ")";
    }

    /** For failure messages: rows as id/grp/lengths, e.g. {@code 7/3/b12,c200}. */
    public static String brief(Collection<List<String>> rows) {
        Map<String, String> out = new TreeMap<>();
        for (List<String> row : rows) {
            StringBuilder text = new StringBuilder(row.get(1));
            row.stream().skip(2).forEach(p -> text.append(',').append(p.isEmpty() ? "-" : p.charAt(0) + "" + p.length()));
            out.merge(row.get(0), text.toString(), (a, b) -> a + " AND " + b);
        }
        return out.toString();
    }
}
