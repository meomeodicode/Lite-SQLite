package lite.sqlite.cli;

import java.util.List;

/**
 * Suggested statements for learning, in short lessons on the sample tables of {@code --demo}. Each
 * lesson works on its own in a fresh demo database. LessonsTest checks what the notes claim.
 */
public final class Lessons {

    /**
     * @param sql one or more statements, each ending with a semicolon
     * @param note what to notice in the result
     * @param refused whether the engine is meant to refuse it
     */
    public record Step(String sql, String note, boolean refused) {
    }

    public record Lesson(String title, List<Step> steps) {
    }

    public static final List<Lesson> ALL = List.of(
            lesson("Read rows",
                    run("SELECT * FROM students;",
                            "Without WHERE you get every row. The engine view also shows page:slot, the row's address: which page of the table file, and which place in that page."),
                    run("SELECT name, grade FROM students WHERE grade > 88;",
                            "The column list picks columns, WHERE picks rows. Rows come back in the order they are stored, because nothing asked for another order."),
                    run("SELECT name FROM students WHERE name = 'bob';",
                            "No rows: = compares text exactly, so 'bob' is not 'Bob'. Some databases ignore case here; the rule is called a collation.")),
            lesson("Full scan or index",
                    run("SELECT * FROM orders WHERE item = 'Atlas';",
                            "Only 3 rows match, but the engine read every page of orders. Without an index on item it must check each row: a full scan."),
                    run("SELECT * FROM orders WHERE id = 542;",
                            "One page instead of all of them. orders has an index on id: a B+ tree that leads from a value to the address of its row."),
                    run("CREATE INDEX idx_orders_item ON orders (item);",
                            "This built a second B+ tree from all the rows. Only its definition is saved; the tree is built again each time the database opens."),
                    run("SELECT * FROM orders WHERE item = 'Atlas';",
                            "The same rows from fewer pages, now in another order: without ORDER BY no order is promised. The price of an index: every later write to orders must update it too."),
                    run("SELECT * FROM orders WHERE id > 1195;",
                            "A full scan again, although id has an index: this engine uses an index only for =. A B+ tree keeps its values sorted, so bigger databases use it for ranges as well.")),
            lesson("Pages in memory",
                    run("SELECT id FROM orders WHERE id < 0;",
                            "No row matches, but the scan needed every page of orders in memory. That memory is the buffer pool: 50 frames of one page each. They are full already, because opening the database reads every page once."),
                    run("SELECT name FROM students WHERE id = 1;",
                            "Reading a page that is already in memory costs no disk read. To load another page when all frames are taken, the engine evicts one that has not been used lately."),
                    run("UPDATE students SET grade = 86 WHERE id = 1;",
                            "The page is now dirty: changed in memory, not yet in the table file. It is written when its frame is needed or when the database closes."),
                    run("SELECT title FROM books WHERE id = 900;",
                            "books alone has more pages than the pool has frames, yet the pages of orders and students are still here. Pages used only once are evicted first, so one long scan cannot push out pages used again. This rule is called LRU-2."),
                    refused("DELETE FROM books;",
                            "Refused: it would change more than 50 pages. Changes that are not committed must stay in memory here, and they do not fit. Bigger databases can write them early and keep undo records."),
                    run("SELECT title FROM books WHERE id = 1;",
                            "Still there: the refused DELETE changed nothing. To delete a lot, delete in parts, such as WHERE id < 300.")),
            lesson("Writes and the log",
                    run("INSERT INTO students (id, name, grade) VALUES (7, 'Grace', 91);",
                            "The change and a COMMIT went to the write-ahead log, and the log was forced to disk. That makes the row safe, even though the table file has not changed."),
                    run("UPDATE orders SET student_id = 2 WHERE item = 'Atlas';",
                            "Three rows, three log records, one COMMIT. If the power fails before the COMMIT is on disk, recovery ignores all three."),
                    run("DELETE FROM students WHERE id = 7;",
                            "After a crash, the next start repeats the logged changes that have a COMMIT, except those a page already holds: each page stores the log position (LSN) of its last change. So recovering twice is as good as once. To see it, use your own database: add a row, close the window without .quit, and open it again.")),
            lesson("All or nothing",
                    run("CREATE TABLE accounts (id INTEGER, owner VARCHAR(20)); CREATE UNIQUE INDEX accounts_id ON accounts (id);",
                            "A unique index does two jobs: it finds rows fast and it refuses duplicates. A PRIMARY KEY in other databases is mostly this."),
                    run("INSERT INTO accounts (id, owner) VALUES (1, 'Ann'); INSERT INTO accounts (id, owner) VALUES (2, 'Ben');",
                            "Two statements, so two COMMITs."),
                    refused("INSERT INTO accounts (id, owner) VALUES (1, 'Eve');",
                            "Refused, because id 1 exists. The rule lives in the database, so no program can forget it."),
                    refused("UPDATE accounts SET id = 5;",
                            "The first row could become 5, but the second would then be a duplicate. So the engine undid the first change too."),
                    run("SELECT * FROM accounts;",
                            "Ids 1 and 2, as before. A statement happens completely or not at all: that is atomicity.")),
            lesson("Why transactions exist",
                    run("CREATE TABLE wallets (owner VARCHAR(20), money INTEGER); INSERT INTO wallets (owner, money) VALUES ('Ann', 100); INSERT INTO wallets (owner, money) VALUES ('Ben', 50);",
                            "Together they own 150. Now move 30 from Ann to Ben."),
                    run("UPDATE wallets SET money = 70 WHERE owner = 'Ann';",
                            "This is already committed. If the power failed now, 30 would be gone: Ann has paid and Ben has nothing."),
                    run("UPDATE wallets SET money = 80 WHERE owner = 'Ben';",
                            "Now it is right again. Bigger databases let you put both updates between BEGIN and COMMIT, so that they count as one. Here each statement is its own transaction.")),
            lesson("Join by hand",
                    run("SELECT student_id FROM orders WHERE id = 542;",
                            "Who placed order 542? The order stores only the student's id, so that a name is kept in one place."),
                    run("SELECT name FROM students WHERE id = 3;",
                            "Take the id, look it up in the other table: that is a join. A nested loop join does this for every row of the first table. This engine has no JOIN, so here you are the loop.")),
            lesson("Inside a page",
                    run("CREATE TABLE notes (id INTEGER, body VARCHAR(80)); INSERT INTO notes (id, body) VALUES (1, 'a'); INSERT INTO notes (id, body) VALUES (2, 'b'); INSERT INTO notes (id, body) VALUES (3, 'c');",
                            "A new table is one page of 4,096 bytes. Slots grow from the front of the page, rows from the back."),
                    run("UPDATE notes SET body = 'much longer text that no longer fits where the row was' WHERE id = 1;",
                            "The row moved inside the page, and its slot now points to the new place."),
                    run("DELETE FROM notes WHERE id = 2;",
                            "The slot is marked as empty. The other rows keep their slots."),
                    run("SELECT * FROM notes;",
                            "Rows 1 and 3 still have slots 0 and 2. Indexes store these addresses, so an address must not change when a row moves.")),
            lesson("Types and limits",
                    run("CREATE TABLE words (id INTEGER, word VARCHAR(5)); INSERT INTO words (id, word) VALUES (1, 'it''s');",
                            "Two single quotes inside text mean one quote, so this stores it's."),
                    refused("INSERT INTO words (id, word) VALUES ('2', 'two');",
                            "'2' is text and id is a number. Some databases convert it silently; this one asks you to be exact."),
                    refused("INSERT INTO words (id, word) VALUES (3, 'elephant');",
                            "Too long for VARCHAR(5). Cutting the text would lose data without telling you."),
                    refused("INSERT INTO words (id) VALUES (4);",
                            "Every column needs a value here. Other databases store NULL, which means unknown and brings its own rules: NULL = NULL is not true.")),
            lesson("What bigger databases add",
                    refused("SELECT * FROM students ORDER BY grade;",
                            "Sorting: a database reads an index in order, or sorts in memory, or on disk when there are too many rows."),
                    refused("SELECT * FROM orders WHERE student_id = 3 AND item = 'Rope';",
                            "Several conditions: a query planner estimates which index leaves the fewest rows to check."),
                    refused("SELECT COUNT(*) FROM orders;",
                            "Aggregates: the engine reads the rows but returns one number. This engine refuses what it does not support instead of guessing."),
                    refused("DROP TABLE students;",
                            "Changing the schema is hard to do safely while others read the table. You have reached the end: now try your own ideas.")));

    /** Shown for the lesson commands on a database that has no sample tables. */
    public static final String DEMO_ONLY = "The lessons use sample tables, so that your own are not changed. Start with --demo to try them.";

    private int lesson;
    private int step;

    /** The step to suggest now, or null after the last one. */
    public Step current() {
        return lesson < ALL.size() ? ALL.get(lesson).steps().get(step) : null;
    }

    /** Where the current step stands, such as {@code Read rows, 2 of 3}. */
    public String heading() {
        return ALL.get(lesson).title() + ", " + (step + 1) + " of " + ALL.get(lesson).steps().size();
    }

    public void advance() {
        if (++step == ALL.get(lesson).steps().size()) {
            step = 0;
            lesson++;
        }
    }

    /** Goes to the start of a lesson; false when there is no lesson with this number, counted from 1. */
    public boolean start(String number) {
        if (!number.matches("\\d{1,3}") || Integer.parseInt(number) < 1 || Integer.parseInt(number) > ALL.size()) {
            return false;
        }
        lesson = Integer.parseInt(number) - 1;
        step = 0;
        return true;
    }

    private static Lesson lesson(String title, Step... steps) {
        return new Lesson(title, List.of(steps));
    }

    private static Step run(String sql, String note) {
        return new Step(sql, note, false);
    }

    private static Step refused(String sql, String note) {
        return new Step(sql, note, true);
    }
}
