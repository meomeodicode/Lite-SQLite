package lite.sqlite.cli.engineview;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import lite.sqlite.cli.Lessons;
import lite.sqlite.cli.RowAddress;
import lite.sqlite.cli.SqlInput;
import lite.sqlite.cli.TableDto;
import lite.sqlite.server.queryengine.EngineSnapshot;
import lite.sqlite.server.queryengine.EngineSnapshot.Access;
import lite.sqlite.server.queryengine.EngineSnapshot.TableInfo;
import lite.sqlite.server.queryengine.QueryEngineImpl;
import lite.sqlite.server.wal.CommitOutcomeUnknownException;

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
    private static final Pattern TABLE_NAME = Pattern.compile("(?i)\\b(?:from|into|update|on)\\s+(\\w+)");
    private static final Pattern ONE_EQUALITY = Pattern.compile("(?is).*\\bwhere\\s+(\\w+)\\s*=\\s*('[^']*'|[^\\s']+)\\s*;?\\s*$");
    private static final List<String> STATEMENTS = List.of("select", "insert", "update", "delete", "create");

    private final QueryEngineImpl engine;
    private final List<Entry> entries = new ArrayList<>();
    private EngineSnapshot snapshot;
    private String how = "Run a statement to see which pages it reads.";
    private boolean quit;
    /** Null outside the demo database. */
    private final Lessons lessons;

    /** The caller keeps ownership of {@code engine} and closes it. */
    ShellSession(QueryEngineImpl engine) {
        this(engine, false);
    }

    /** @param demo whether {@code engine} holds the sample tables, which the lessons need */
    ShellSession(QueryEngineImpl engine, boolean demo) {
        this.engine = engine;
        this.lessons = demo ? new Lessons() : null;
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

    /** The statement the lessons suggest next, or null. */
    String suggestion() {
        return lessons == null || lessons.current() == null ? null : lessons.current().sql();
    }

    /** Runs the suggested statement and says what to notice; does nothing when there is none. */
    void runSuggestion() {
        if (suggestion() == null) {
            return;
        }
        Lessons.Step step = lessons.current();
        String heading = "-- " + lessons.heading();
        lessons.advance();
        run(step.sql());
        add(Entry.message(heading, step.note(), Tone.NORMAL));
    }

    boolean wantsQuit() {
        return quit;
    }

    /** Runs every statement in {@code input}, separated by semicolons, up to the first exit. */
    void run(String input) {
        for (String statement : split(input)) {
            if (SqlInput.isExit(statement)) {
                quit = true;
                return;
            }
            if (SqlInput.verb(statement).startsWith(".")) {
                command(SqlInput.code(statement));
            } else {
                add(execute(statement));
            }
        }
    }

    /** Shows a warning the engine printed while it ran the last statements. */
    void warn(String warning) {
        add(Entry.message("-- engine warning", warning, Tone.BAD));
    }

    private void add(Entry entry) {
        if (entries.size() == MAX_ENTRIES) {
            entries.remove(0);
        }
        entries.add(entry);
    }

    private void command(String text) {
        String[] words = text.toLowerCase(Locale.ROOT).split("\\s+", 2);
        if (words[0].equals(".learn") || words[0].equals(".next")) {
            learn(text, words);
            return;
        }
        switch (text.toLowerCase(Locale.ROOT)) {
            case ".clear" -> entries.clear();
            case ".tables" -> add(tables(text));
            case ".help" -> add(new Entry(text, List.of("type", "to"), List.of(
                    List.of("any SQL", "SELECT, INSERT, UPDATE, DELETE, CREATE TABLE, CREATE INDEX"),
                    List.of(".learn, .learn 2", "list the lessons, or start one (with --demo)"),
                    List.of(".next", "run the suggested statement; so does Enter at an empty prompt"),
                    List.of(".tables", "list tables, columns and indexes"),
                    List.of(".clear", "clear the screen"),
                    List.of(".quit", "close the database")), null, "PgUp, PgDn or the mouse wheel scroll. Hold Shift to select text with the mouse.", Tone.NORMAL, -1, 0));
            default -> add(Entry.message(text, "No command " + text + ". Type .help for the list.", Tone.BAD));
        }
    }

    private void learn(String text, String[] words) {
        if (lessons == null) {
            add(Entry.message(text, Lessons.DEMO_ONLY, Tone.NORMAL));
        } else if (words[0].equals(".next")) {
            if (suggestion() == null) {
                add(Entry.message(text, "That was the last lesson. .learn lists them all.", Tone.NORMAL));
            }
            runSuggestion();
        } else if (words.length == 1) {
            List<List<String>> rows = new ArrayList<>();
            for (Lessons.Lesson lesson : Lessons.ALL) {
                rows.add(List.of(String.valueOf(rows.size() + 1), lesson.title(), String.valueOf(lesson.steps().size())));
            }
            add(new Entry(text, List.of("", "lesson", "steps"), rows, null, "Type .learn and a number to start one.", Tone.NORMAL, -1, 0));
        } else if (lessons.start(words[1])) {
            add(Entry.message(text, "Press Enter at the empty prompt to run each suggested statement.", Tone.NORMAL));
        } else {
            add(Entry.message(text, "There is no lesson " + words[1] + ". Type .learn for the list.", Tone.BAD));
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
        String verb = SqlInput.verb(sql);
        String shown = oneLine(sql);
        if (!STATEMENTS.contains(verb)) {
            how = "Nothing ran.";
            return Entry.message(shown, "Not a statement this database knows. Type .help for the list.", Tone.BAD);
        }

        TableDto result;
        try {
            result = SqlInput.run(engine, sql);
        } catch (RuntimeException e) {
            result = TableDto.forError(String.valueOf(e.getMessage()));
        }
        snapshot = engine.snapshot();
        if (result.getErrorMessage() != null) {
            how = result.getErrorMessage().contains(CommitOutcomeUnknownException.SUMMARY)
                    ? "The outcome is unknown. Reopen the database and check before retrying."
                    : "The statement failed and changed nothing.";
            return Entry.message(shown, explain(SqlInput.code(sql), result.getErrorMessage()), Tone.BAD);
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
        return new Entry(oneLine(sql), result.getColumnNames(), List.copyOf(rows.subList(0, shown)),
                result.getRowAddresses() == null ? null : List.copyOf(result.getRowAddresses().subList(0, shown)),
                note, Tone.NORMAL, access == null ? -1 : read, total);
    }

    private Entry changed(String sql, String verb, TableDto result) {
        if (verb.equals("create")) {
            how = "The table list on disk was updated.";
            return Entry.message(oneLine(sql), SqlInput.isCreateIndex(sql) ? "Index created" : "Table created", Tone.GOOD);
        }
        int pages = snapshot.pagesChanged();
        how = pages == 0 ? "No row matched, so no page changed."
                : "Saved to the log on disk first. " + count(pages, "page")
                        + " changed in memory and will reach the table file later.";
        String affected = result.getRows().get(0).get(0).replaceAll("\\D.*", "");
        String done = switch (verb) {
            case "insert" -> " added";
            case "delete" -> " deleted";
            default -> " updated";
        };
        return Entry.message(oneLine(sql), count(Integer.parseInt(affected), "row") + done, Tone.GOOD);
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
        if (error.contains("Column '") && error.contains("does not exist in table")) {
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

    /** A statement as the results list shows it; the engine gets it with its line ends. */
    private static String oneLine(String sql) {
        return sql.replaceAll("\\s*\\R\\s*", " ");
    }

    /** Splits as the plain shell does. */
    static List<String> split(String input) {
        return SqlInput.split(input);
    }
}
