package lite.sqlite.cli.engineview;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import lite.sqlite.cli.RowAddress;
import lite.sqlite.cli.TableDto;
import lite.sqlite.server.queryengine.EngineSnapshot;
import lite.sqlite.server.queryengine.EngineSnapshot.Access;
import lite.sqlite.server.queryengine.EngineSnapshot.LogLine;
import lite.sqlite.server.queryengine.EngineSnapshot.TableInfo;
import lite.sqlite.server.queryengine.QueryEngineImpl;

/** Runs what the user typed and keeps the results. Knows nothing about the terminal. */
final class ShellSession {

    enum Tone { NORMAL, GOOD, BAD }

    /**
     * One statement and its result.
     *
     * @param addresses where each row is stored, or null
     * @param pagesRead pages of the table this SELECT read, or -1
     */
    record Entry(String sql, List<String> columns, List<List<String>> rows, List<RowAddress> addresses,
            String note, Tone tone, int pagesRead, int tablePages) {

        static Entry message(String sql, String note, Tone tone) {
            return new Entry(sql, List.of(), List.of(), null, note, tone, -1, 0);
        }
    }

    static final int MAX_ENTRIES = 50;
    private static final int MAX_ROWS = 200;
    private static final Pattern FIRST_WORD = Pattern.compile("^\\s*(\\w+)");
    private static final Pattern CREATE_INDEX = Pattern.compile("(?is)^\\s*create\\s+(unique\\s+)?index\\b.*");
    private static final Pattern TABLE_NAME = Pattern.compile("(?i)\\b(?:from|into|update|on)\\s+(\\w+)");
    private static final Pattern ONE_EQUALITY = Pattern.compile("(?is).*\\bwhere\\s+(\\w+)\\s*=\\s*('[^']*'|[^\\s']+)\\s*;?\\s*$");
    private static final List<String> STATEMENTS = List.of("select", "insert", "update", "delete", "create");

    private final QueryEngineImpl engine;
    private final List<Entry> entries = new ArrayList<>();
    private EngineSnapshot snapshot;
    private String how = "Run a statement to see which pages it reads.";
    private boolean quit;

    /** The caller keeps ownership of {@code engine} and closes it. */
    ShellSession(QueryEngineImpl engine) {
        this.engine = engine;
        engine.startTracing();
        snapshot = engine.snapshot();
    }

    List<Entry> entries() {
        return entries;
    }

    EngineSnapshot snapshot() {
        return snapshot;
    }

    String how() {
        return how;
    }

    boolean wantsQuit() {
        return quit;
    }

    /** Runs every statement in {@code input}, separated by semicolons. */
    void run(String input) {
        for (String statement : split(input)) {
            if (statement.startsWith(".") || statement.equalsIgnoreCase("exit") || statement.equalsIgnoreCase("quit")) {
                command(statement);
            } else {
                add(execute(statement));
            }
        }
    }

    private void add(Entry entry) {
        if (entries.size() == MAX_ENTRIES) {
            entries.remove(0);
        }
        entries.add(entry);
    }

    private void command(String text) {
        switch (text.toLowerCase(Locale.ROOT)) {
            case ".quit", ".exit", "exit", "quit" -> quit = true;
            case ".clear" -> entries.clear();
            case ".tables" -> add(tables(text));
            case ".help" -> add(new Entry(text, List.of("type", "to"), List.of(
                    List.of("any SQL", "SELECT, INSERT, UPDATE, DELETE, CREATE TABLE, CREATE INDEX"),
                    List.of(".tables", "list tables, columns and indexes"),
                    List.of(".clear", "clear the screen"),
                    List.of(".quit", "close the database")), null, "PgUp, PgDn or the mouse wheel scroll. Hold Shift to select text with the mouse.", Tone.NORMAL, -1, 0));
            default -> add(Entry.message(text, "No command " + text + ". Type .help for the list.", Tone.BAD));
        }
    }

    private Entry tables(String text) {
        if (snapshot.tables().isEmpty()) {
            return Entry.message(text, "No tables yet. Create one with CREATE TABLE name (id INTEGER, name VARCHAR(50));", Tone.NORMAL);
        }
        List<List<String>> rows = snapshot.tables().stream()
                .map(t -> List.of(t.name(), String.join(", ", t.columns()), String.join(", ", t.indexes())))
                .toList();
        return new Entry(text, List.of("table", "columns", "indexes"), rows, null, count(rows.size(), "table"), Tone.NORMAL, -1, 0);
    }

    private Entry execute(String sql) {
        Matcher word = FIRST_WORD.matcher(sql);
        String verb = word.find() ? word.group(1).toLowerCase(Locale.ROOT) : "";
        if (!STATEMENTS.contains(verb)) {
            how = "Nothing ran.";
            return Entry.message(sql, "Not a statement this database knows. Type .help for the list.", Tone.BAD);
        }

        TableDto result;
        try {
            result = verb.equals("select") ? engine.doQuery(sql)
                    : CREATE_INDEX.matcher(sql).matches() ? engine.doCreateIndex(sql) : engine.doUpdate(sql);
        } catch (RuntimeException e) {
            result = TableDto.forError(String.valueOf(e.getMessage()));
        }
        snapshot = engine.snapshot();
        if (result.getErrorMessage() != null) {
            how = "The statement failed and changed nothing.";
            return Entry.message(sql, explain(sql, result.getErrorMessage()), Tone.BAD);
        }
        return verb.equals("select") ? selected(sql, result) : changed(sql, verb, result);
    }

    private Entry selected(String sql, TableDto result) {
        List<List<String>> rows = result.getRows();
        String note = count(rows.size(), "row") + (rows.size() > MAX_ROWS ? ", first " + MAX_ROWS + " shown" : "");
        int shown = Math.min(rows.size(), MAX_ROWS);
        Access access = snapshot.access();
        int read = 0;
        int total = 0;
        if (access != null) {
            total = access.tablePages();
            read = (int) snapshot.pagesRead().stream().filter(p -> p.table().equals(access.table())).count();
            Matcher equality = ONE_EQUALITY.matcher(sql);
            how = access.index() != null
                    ? "Used index " + access.index() + ". Read " + read + " of " + count(total, "page") + "."
                    : "Read the whole table, " + count(total, "page") + "."
                            + (equality.matches() ? " There is no index on " + equality.group(1) + "." : "");
        }
        return new Entry(sql, result.getColumnNames(), List.copyOf(rows.subList(0, shown)),
                result.getRowAddresses() == null ? null : List.copyOf(result.getRowAddresses().subList(0, shown)),
                note, Tone.NORMAL, access == null ? -1 : read, total);
    }

    private Entry changed(String sql, String verb, TableDto result) {
        if (verb.equals("create")) {
            how = "The table list on disk was updated.";
            return Entry.message(sql, CREATE_INDEX.matcher(sql).matches() ? "Index created" : "Table created", Tone.GOOD);
        }
        long pages = snapshot.log().stream().filter(LogLine::byLastStatement).map(LogLine::ref)
                .filter(ref -> ref != null).distinct().count();
        how = pages == 0 ? "No row matched, so no page changed."
                : "Saved to the log on disk first. " + count((int) pages, "page")
                        + " changed in memory and will reach the table file later.";
        String affected = result.getRows().get(0).get(0).replaceAll("\\D.*", "");
        String done = switch (verb) {
            case "insert" -> " added";
            case "delete" -> " deleted";
            default -> " updated";
        };
        return Entry.message(sql, count(Integer.parseInt(affected), "row") + done, Tone.GOOD);
    }

    /** The engine's message, or a more helpful one when the table name is unknown. */
    private String explain(String sql, String error) {
        Matcher name = TABLE_NAME.matcher(sql);
        boolean creating = sql.trim().toLowerCase(Locale.ROOT).startsWith("create table");
        if (!creating && name.find()) {
            String wanted = name.group(1);
            List<String> known = snapshot.tables().stream().map(TableInfo::name).toList();
            if (!known.contains(wanted)) {
                String near = known.stream().filter(t -> distance(t, wanted) <= 2).findFirst().orElse(null);
                return "No table named " + wanted + "." + (near != null ? " Did you mean " + near + "?"
                        : known.isEmpty() ? " There are no tables yet." : " Type .tables for the list.");
            }
        }
        if (error.contains("Index -1 out of bounds")) { // the engine's answer to an unknown column in a SELECT
            return "That table has no such column. Type .tables to see its columns.";
        }
        return error.replaceFirst("^ERROR: ", "");
    }

    private static int distance(String a, String b) {
        int[][] d = new int[a.length() + 1][b.length() + 1];
        for (int i = 0; i <= a.length(); i++) {
            for (int j = 0; j <= b.length(); j++) {
                d[i][j] = i == 0 ? j : j == 0 ? i
                        : Math.min(Math.min(d[i - 1][j], d[i][j - 1]) + 1,
                                d[i - 1][j - 1] + (a.charAt(i - 1) == b.charAt(j - 1) ? 0 : 1));
            }
        }
        return d[a.length()][b.length()];
    }

    static String count(int n, String noun) {
        return n + " " + noun + (n == 1 ? "" : "s");
    }

    /** Splits at semicolons outside quotes; drops empty parts. */
    static List<String> split(String input) {
        List<String> parts = new ArrayList<>();
        StringBuilder part = new StringBuilder();
        boolean quoted = false;
        for (char c : input.toCharArray()) {
            quoted ^= c == '\'';
            if (c == ';' && !quoted) {
                parts.add(part.toString().trim());
                part.setLength(0);
            } else {
                part.append(c);
            }
        }
        parts.add(part.toString().trim());
        parts.removeIf(String::isEmpty);
        return parts;
    }
}
