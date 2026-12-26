package lite.sqlite.server.queryengine;

import java.io.IOException;
import java.lang.reflect.Method;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.stream.Collectors;

import lite.sqlite.cli.TableDto;
import lite.sqlite.events.NoOpEventEmitter;
import lite.sqlite.events.api.EventEmitter;
import lite.sqlite.server.catalog.CatalogStore;
import lite.sqlite.server.storage.Page;
import lite.sqlite.server.storage.io.FileIO;
import lite.sqlite.server.storage.io.RandomAccessFileIO;
import lite.sqlite.server.storage.record.DataType;
import lite.sqlite.server.storage.record.Schema;
import lite.sqlite.server.storage.record.SlottedRecordPage;
import lite.sqlite.server.storage.table.Table;
import lite.sqlite.server.wal.WalEntry;
import lite.sqlite.server.wal.WalReader;
import lite.sqlite.server.wal.WalRecord.Commit;
import lite.sqlite.server.wal.WalRecord.PageChange;
import lite.sqlite.server.wal.WalWriter;
import lite.sqlite.testing.RecordingIO;
import lite.sqlite.testing.RecordingIO.Op;
import lite.sqlite.testing.SimulatedDisk;
import lite.sqlite.testing.SimulatedDisk.Kind;

/**
 * Runs one scenario of the learning site's Lab tab on the real engine and prints, as JSON, what the
 * client heard and what the log and the table file held after every step. {@code learn/run-labs.py} runs
 * each scenario twice, the second time with one rule removed from the engine. Not a test: it records
 * what happens and does not judge the engine.
 */
public final class RecoveryLab {

    private static final String ALICE = "INSERT INTO users (id, name) VALUES (1, 'alice')";
    private static final String BOB = "INSERT INTO users (id, name) VALUES (2, 'bob')";
    private static final int EXPLORER_SEEDS = 14;

    private final Path root;
    private Path dir;
    private final boolean broken;
    private final List<String> steps = new ArrayList<>();
    private EventEmitter emitter = new NoOpEventEmitter();
    private SimulatedDisk disk = new SimulatedDisk();
    private QueryEngineImpl db;
    private String lastError;

    private RecoveryLab(Path root, boolean broken) {
        this.root = root;
        this.dir = root.resolve("db");
        this.broken = broken;
    }

    /** Arguments: scenario id, an empty directory, "kept" or "broken". */
    public static void main(String[] args) throws Exception {
        RecoveryLab lab = new RecoveryLab(Path.of(args[1]), args[2].equals("broken"));
        String result = args[0].equals("explorer") ? lab.explorer() : lab.run(args[0]);
        System.out.println("LAB:" + result);
    }

    private String run(String id) throws Exception {
        boolean good = switch (id) {
            case "replay" -> replay();
            case "commit-filter" -> commitFilter();
            case "index-order" -> indexOrder();
            case "log-first" -> logFirst();
            case "page-lsn" -> pageLsn();
            case "emptied-log" -> emptiedLog();
            case "half-written" -> halfWritten();
            case "check-first" -> checkFirst();
            case "ghost-table" -> ghostTable();
            case "map-lies" -> mapLies();
            case "free-space" -> freeSpace();
            case "undo" -> undo();
            case "event" -> event();
            case "cost" -> cost();
            default -> throw new IllegalArgumentException(id);
        };
        return "{\"good\":" + good + ",\"steps\":[" + String.join(",", steps) + "]}";
    }

    /* ---------------------------------------------------------------- scenarios: true = nothing went wrong */

    private boolean replay() throws Exception {
        create();
        sql(ALICE);
        sql(BOB);
        sql("DELETE FROM users WHERE id = 1");
        powerLoss();
        open();
        return rows().equals(List.of("2 bob"));
    }

    private boolean commitFilter() throws Exception {
        create();
        sql("CREATE UNIQUE INDEX idx_name ON users (name)");
        sql(ALICE);
        sql(BOB);
        sql("UPDATE users SET name = 'same'");
        sql("INSERT INTO users (id, name) VALUES (3, 'carol')");
        powerLoss();
        open();
        return rows().equals(List.of("1 alice", "2 bob", "3 carol"));
    }

    private boolean indexOrder() throws Exception {
        create();
        sql("CREATE UNIQUE INDEX idx_id ON users (id)");
        sql("INSERT INTO users (id, name) VALUES (7, 'alice')");
        powerLoss();
        open();
        sql("INSERT INTO users (id, name) VALUES (7, 'again')");
        boolean rejected = lastError != null;
        close();
        open();
        return rejected && rows().equals(List.of("7 alice"));
    }

    private boolean logFirst() throws Exception {
        create();
        sql(ALICE);
        SimulatedDisk running = disk;
        running.beforeEachOperation(op -> {
            if (op.kind() == Kind.FORCE && op.file().endsWith(WalWriter.FILE_NAME)) {
                running.killProcess();
            }
        });
        String reply = reply(BOB);
        running.beforeEachOperation(op -> {});
        db = null;
        step("Process killed between the log write and its fsync: " + BOB, reply.isEmpty() ? "OK" : "no answer", "crash");
        open();

        Path chosen = null;
        int ahead = 0;
        int written = 0;
        int images = 64;
        for (int seed = 0; seed < images; seed++) {
            Path image = root.resolve("image-" + seed);
            running.imageAfterPowerLoss(seed, image);
            long logEnd = logEnd(Files.readAllBytes(image.resolve("wal.log")));
            Page page = new Page(Arrays.copyOf(Files.readAllBytes(image.resolve("users.tbl")), Page.PAGE_SIZE));
            long pageLsn = page.getLong(Page.PAGE_LSN_OFFSET);
            if (!page.verifyChecksum() || pageLsn == 0) {
                continue; // the page was half-written, or did not reach the disk: another story
            }
            written++;
            if (pageLsn > logEnd) {
                ahead++;
                chosen = ahead == 1 ? image : chosen;
            } else if (chosen == null) {
                chosen = image;
            }
        }
        running.crash();
        dir = chosen;
        disk = new SimulatedDisk();
        db = null;
        step("Power loss during recovery. Of " + images + " simulated outcomes, the whole page reached the disk in "
                + written + ", and in " + ahead + " of those it is ahead of the log", "", "crash");
        open();
        if (db == null) {
            return false; // since T043 a page ahead of the log is refused: no silent loss, but no database either
        }
        sql("INSERT INTO users (id, name) VALUES (3, 'ann')");
        boolean acknowledged = lastError == null;
        powerLoss();
        open();
        return acknowledged && rows().contains("3 ann");
    }

    private boolean pageLsn() throws Exception {
        create();
        sql(ALICE);
        sql(BOB);
        close();
        open();
        return rows().equals(List.of("1 alice", "2 bob"));
    }

    private boolean emptiedLog() throws Exception {
        create();
        sql(ALICE);
        sql(BOB);
        close();
        disk.crash(); // everything is fsynced; this only releases the file handles
        Files.write(dir.resolve("wal.log"), new byte[0]);
        disk = new SimulatedDisk();
        step("Someone empties wal.log to save disk space", "", "");
        open();
        if (db == null) {
            return true; // refused before anything could be lost
        }
        sql("INSERT INTO users (id, name) VALUES (3, 'carol')");
        powerLoss();
        open();
        return rows().contains("3 carol");
    }

    private boolean halfWritten() throws Exception {
        create();
        for (int id = 1; id <= 5; id++) {
            sql("INSERT INTO users (id, name) VALUES (" + id + ", 'row" + id + "')");
        }
        powerLoss();
        open(); // recovery writes block 0, without an fsync
        SimulatedDisk running = disk;
        Path torn = null;
        for (int seed = 0; torn == null && seed < 200; seed++) {
            Path image = root.resolve("image-" + seed);
            running.imageAfterPowerLoss(seed, image);
            torn = new Page(Arrays.copyOf(Files.readAllBytes(image.resolve("users.tbl")), Page.PAGE_SIZE)).verifyChecksum()
                    ? null : image;
        }
        running.crash();
        dir = torn;
        disk = new SimulatedDisk();
        db = null;
        step("Power loss while that page is written: only some of its sectors reach the disk", "", "crash");
        open();
        return rows().size() == 5;
    }

    private boolean checkFirst() throws Exception {
        create();
        sql(ALICE);
        powerLoss();
        appendToLog(PageChange.insert(99, "users.tbl", 1, 5, new byte[] {0, 0, 0, 9, 0}));
        step("Damage: the log now ends with a change for slot 5 of block 1, which cannot be right", "", "");
        return refusedWithoutChange();
    }

    private boolean ghostTable() throws Exception {
        create();
        sql(ALICE);
        powerLoss();
        appendToLog(PageChange.insert(99, "ghost.tbl", 0, 0, new byte[] {0, 0, 0, 9, 0}));
        step("The log has a committed change for ghost.tbl, which the catalog does not list", "", "");
        return refusedWithoutChange();
    }

    private boolean refusedWithoutChange() throws Exception {
        Map<String, byte[]> before = files();
        open();
        boolean refused = db == null;
        if (!refused) {
            close();
        }
        Map<String, byte[]> after = files();
        List<String> changed = new ArrayList<>();
        after.forEach((name, bytes) -> {
            if (!Arrays.equals(bytes, before.get(name))) {
                changed.add(name);
            }
        });
        step("Compare every file with how it was before the open",
                changed.isEmpty() ? "all files identical" : "changed: " + String.join(", ", changed),
                changed.isEmpty() ? "" : "error");
        return refused && changed.isEmpty();
    }

    private Map<String, byte[]> files() throws IOException {
        Map<String, byte[]> files = new TreeMap<>();
        for (String name : List.of("catalog.dat", "ghost.tbl", "users.tbl", "wal.log")) {
            if (Files.exists(dir.resolve(name))) {
                files.put(name, visible(name));
            }
        }
        return files;
    }

    private boolean mapLies() throws Exception {
        create();
        int count = fillBlockZero();
        Method map = Table.class.getDeclaredMethod("freeSpaceMap");
        map.setAccessible(true);
        Object freeSpace = map.invoke(db.tableForTest("users"));
        Method set = freeSpace.getClass().getDeclaredMethod("set", int.class, int.class);
        set.setAccessible(true);
        set.invoke(freeSpace, 0, Page.PAGE_SIZE);
        step("Make the map lie: it now says block 0 is empty", "", "");
        sql(padded(count + 1));
        return lastError == null && rows().size() == count + 1;
    }

    private boolean freeSpace() throws Exception {
        create();
        int count = fillBlockZero();
        sql(padded(count + 1));
        sql("DELETE FROM users");
        for (int id = 101; id <= 125; id++) {
            quietly(padded(id));
        }
        step("INSERT 25 rows of the same size: two blocks have room for 38", "OK", "");
        return visible("users.tbl").length == 2 * Page.PAGE_SIZE;
    }

    /** Fills block 0 until the next row would need block 1. */
    private int fillBlockZero() throws Exception {
        int count = 19;
        for (int id = 1; id <= count; id++) {
            quietly(padded(id));
        }
        step("INSERT " + count + " rows of 200 characters: block 0 is full", "OK", "");
        return count;
    }

    private static String padded(int id) {
        return "INSERT INTO users (id, name) VALUES (" + id + ", '" + "x".repeat(200) + "')";
    }

    private void quietly(String sql) {
        String reply = reply(sql);
        if (!reply.isEmpty()) {
            throw new IllegalStateException(reply);
        }
    }

    private boolean undo() throws Exception {
        create();
        sql("CREATE UNIQUE INDEX idx_name ON users (name)");
        sql(ALICE);
        sql(BOB);
        sql("UPDATE users SET name = 'same'");
        sql("INSERT INTO users (id, name) VALUES (3, 'carol')");
        close();
        open();
        return rows().equals(List.of("1 alice", "2 bob", "3 carol"));
    }

    private boolean event() throws Exception {
        emitter = event -> {
            throw new IllegalStateException("broker rejected the event");
        };
        create();
        sql(ALICE);
        if (lastError != null) {
            emitter = new NoOpEventEmitter();
            sql(ALICE, "The client got an error, so it retries: ");
        }
        return rows().equals(List.of("1 alice"));
    }

    private boolean cost() throws Exception {
        RecordingIO io = new RecordingIO(disk);
        db = new QueryEngineImpl(dir.toFile(), emitter, new CatalogStore(dir, io), io);
        quietly("CREATE TABLE users (id INTEGER, name VARCHAR(255))");
        io.clear();
        for (int id = 1; id <= 1000; id++) {
            quietly("INSERT INTO users (id, name) VALUES (" + id + ", 'user-" + id + "')");
        }
        steps.add("{\"t\":" + json("1,000 single-row INSERTs, counted at the file layer") + ",\"metrics\":["
                + metric("Log fsyncs", io.count("wal.log", Op.FORCE)) + ","
                + metric("Table fsyncs", io.countSuffix(".tbl", Op.FORCE)) + ","
                + metric("Log bytes", bytesWritten(io, "wal.log")) + ","
                + metric("Table bytes", bytesWritten(io, ".tbl")) + "]}");
        return io.countSuffix(".tbl", Op.FORCE) == 0;
    }

    private static long bytesWritten(RecordingIO io, String suffix) {
        return io.calls().stream().filter(c -> c.file().endsWith(suffix) && c.op() == Op.WRITE)
                .mapToLong(RecordingIO.Call::length).sum();
    }

    private static String metric(String name, long value) {
        return "[" + json(name) + "," + value + "]";
    }

    /* ---------------------------------------------------------------- crash explorer */

    /** Cuts the power before every disk operation of one workload, with several outcomes of each cut. */
    private String explorer() throws Exception {
        List<String> workload = List.of(ALICE, BOB, "UPDATE users SET name = 'bo' WHERE id = 2",
                "DELETE FROM users WHERE id = 1", "INSERT INTO users (id, name) VALUES (3, 'carol')");
        List<List<String>> states = List.of(List.of(), List.of("1 alice"), List.of("1 alice", "2 bob"),
                List.of("1 alice", "2 bo"), List.of("2 bo"), List.of("2 bo", "3 carol"));
        db = engine();
        quietly("CREATE TABLE users (id INTEGER, name VARCHAR(255))");
        List<String> columns = new ArrayList<>();
        int[] acknowledged = {0};
        disk.beforeEachOperation(op -> {
            List<String> cells = new ArrayList<>();
            for (int seed = 0; seed < EXPLORER_SEEDS; seed++) {
                Path image = root.resolve("op" + op.number() + "-" + seed);
                disk.imageAfterPowerLoss(seed, image);
                cells.add(outcome(image, states, acknowledged[0]));
            }
            String running = acknowledged[0] < workload.size() ? workload.get(acknowledged[0]) : "close()";
            columns.add("{\"op\":" + json(op.kind() + " " + op.file().getFileName()) + ",\"running\":" + json(running)
                    + ",\"acked\":" + acknowledged[0] + ",\"cells\":[" + String.join(",", cells) + "]}");
        });
        for (String sql : workload) {
            quietly(sql);
            acknowledged[0]++;
        }
        db.close();
        disk.beforeEachOperation(op -> {});
        disk.crash();
        return "{\"states\":" + states.stream().map(RecoveryLab::jsonList).collect(Collectors.joining(",", "[", "]"))
                + ",\"columns\":[" + String.join(",", columns) + "]}";
    }

    private static String outcome(Path image, List<List<String>> states, int acknowledged) {
        String kind;
        List<String> rows;
        QueryEngineImpl after = null;
        try {
            after = new QueryEngineImpl(image.toFile());
            TableDto result = after.doQuery("SELECT * FROM users");
            if (result.getErrorMessage() != null) {
                kind = "unreadable";
                rows = List.of(result.getErrorMessage());
            } else {
                rows = result.getRows().stream().map(r -> String.join(" ", r)).toList();
                boolean withRunning = acknowledged + 1 < states.size() && rows.equals(states.get(acknowledged + 1));
                kind = rows.equals(states.get(acknowledged)) ? "absent" : withRunning ? "present" : "wrong";
            }
        } catch (RuntimeException e) {
            kind = "refused";
            rows = List.of(String.valueOf(e.getMessage()));
        } finally {
            if (after != null) {
                after.close();
            }
        }
        return "{\"k\":" + json(kind) + ",\"rows\":" + jsonList(rows) + "}";
    }

    /* ---------------------------------------------------------------- actions, each records one step */

    private QueryEngineImpl engine() {
        return new QueryEngineImpl(dir.toFile(), event -> emitter.emit(event), new CatalogStore(dir, disk), disk);
    }

    private void create() throws Exception {
        db = engine();
        sql("CREATE TABLE users (id INTEGER, name VARCHAR(255))");
    }

    private void sql(String sql) throws Exception {
        sql(sql, "");
    }

    private void sql(String sql, String prefix) throws Exception {
        String reply = reply(sql);
        step(prefix + shorten(sql), reply.isEmpty() ? "OK" : reply, reply.isEmpty() ? "" : "error");
    }

    /** Empty when the statement succeeded. */
    private String reply(String sql) {
        boolean index = sql.startsWith("CREATE") && sql.contains("INDEX");
        lastError = (index ? db.doCreateIndex(sql) : db.doUpdate(sql)).getErrorMessage();
        return lastError == null ? "" : lastError;
    }

    private void open() throws Exception {
        try {
            db = engine();
            step("Open the database", "OK", "");
        } catch (RuntimeException e) {
            db = null;
            step("Open the database", "REFUSED: " + e.getMessage(), "error");
        }
    }

    private void close() throws Exception {
        db.close();
        db = null;
        step("Close the database cleanly: every page is written and fsynced", "OK", "");
    }

    private void powerLoss() throws Exception {
        disk.crash();
        disk = new SimulatedDisk();
        db = null;
        step("Power loss: memory and everything not fsynced is gone", "", "crash");
    }

    /** Call after {@link #powerLoss}, while no engine is open. */
    private void appendToLog(PageChange change) throws IOException {
        disk.crash();
        try (WalWriter log = WalWriter.open(RandomAccessFileIO.PROVIDER, dir.resolve("wal.log"))) {
            log.append(change);
            log.forceUpTo(log.append(new Commit(change.statementId())));
        }
        disk = new SimulatedDisk();
    }

    /* ---------------------------------------------------------------- what is where */

    private void step(String title, String client, String kind) throws Exception {
        steps.add("{\"t\":" + json(title) + ",\"client\":" + json(client.replace("ERROR: ", "")) + ",\"kind\":" + json(kind)
                + ",\"db\":" + (db == null ? "null" : jsonList(summary(rows()))) + ",\"log\":[" + String.join(",", logItems())
                + "],\"tbl\":[" + String.join(",", pageItems()) + "]}");
    }

    private List<String> rows() {
        if (db == null) {
            return List.of();
        }
        TableDto result = db.doQuery("SELECT * FROM users");
        return result.getErrorMessage() != null ? List.of(result.getErrorMessage())
                : result.getRows().stream().map(r -> String.join(" ", r)).toList();
    }

    private static List<String> summary(List<String> rows) {
        return rows.size() > 6 ? List.of(rows.size() + " rows") : rows.stream().map(RecoveryLab::shorten).toList();
    }

    private static String shorten(String text) {
        return text.replace("x".repeat(200), "xxx\u2026");
    }

    /** The file as the running process sees it, OS cache included. */
    private byte[] visible(String name) throws IOException {
        FileIO file = disk.open(dir.resolve(name));
        byte[] bytes = new byte[(int) file.size()];
        file.read(0, ByteBuffer.wrap(bytes));
        return bytes;
    }

    private static long logEnd(byte[] log) {
        return WalReader.parse(log).validEnd();
    }

    private List<String> logItems() throws IOException {
        if (!Files.exists(dir.resolve("wal.log"))) {
            return List.of();
        }
        long durableEnd = logEnd(Files.readAllBytes(dir.resolve("wal.log")));
        List<WalEntry> entries = WalReader.parse(visible("wal.log")).entries();
        List<String> items = new ArrayList<>();
        int from = entries.size() > 14 ? entries.size() - 8 : 0;
        if (from > 0) {
            items.add(item(from + " earlier records", true));
        }
        for (WalEntry entry : entries.subList(from, entries.size())) {
            String text;
            if (entry.record() instanceof PageChange c) {
                text = c.type() + " " + (c.bytes().length > 5 ? shorten(decode(c.bytes())) : "slot " + c.slot())
                        + (c.file().equals("users.tbl") ? "" : " in " + c.file());
            } else {
                text = "COMMIT";
            }
            items.add(item(text + " \u00b7 stmt " + entry.record().statementId() + " \u00b7 LSN " + entry.lsn(),
                    entry.lsn() <= durableEnd));
        }
        return items;
    }

    private static String decode(byte[] row) {
        ByteBuffer buffer = ByteBuffer.wrap(row);
        int id = buffer.getInt();
        byte[] name = new byte[buffer.get() & 0xFF];
        buffer.get(name);
        return id + " " + new String(name, StandardCharsets.UTF_8);
    }

    private List<String> pageItems() throws IOException {
        if (!Files.exists(dir.resolve("users.tbl"))) {
            return List.of();
        }
        byte[] durable = Files.readAllBytes(dir.resolve("users.tbl"));
        byte[] visible = visible("users.tbl");
        List<String> items = new ArrayList<>();
        for (int at = 0; at < visible.length; at += Page.PAGE_SIZE) {
            byte[] now = Arrays.copyOfRange(visible, at, at + Page.PAGE_SIZE);
            byte[] safe = at < durable.length ? Arrays.copyOfRange(durable, at, at + Page.PAGE_SIZE) : null;
            boolean same = Arrays.equals(now, safe);
            if (!same && safe != null) {
                items.add(item(describe(at / Page.PAGE_SIZE, safe), true));
            }
            items.add(item(describe(at / Page.PAGE_SIZE, now), same));
        }
        return items;
    }

    private static String describe(int block, byte[] bytes) {
        Page page = new Page(bytes);
        if (!page.verifyChecksum()) {
            return "block " + block + ": unreadable";
        }
        Schema schema = new Schema();
        schema.addColumn("id", DataType.INTEGER, 0);
        schema.addColumn("name", DataType.VARCHAR, 255);
        List<String> rows = new SlottedRecordPage(page, schema, null, null).getAllRecords().stream()
                .map(r -> r.getRecord()[0] + " " + r.getRecord()[1]).toList();
        return "block " + block + ": " + (rows.isEmpty() ? "no rows" : String.join(", ", summary(rows)))
                + " \u00b7 page LSN " + page.getLong(Page.PAGE_LSN_OFFSET);
    }

    private static String item(String text, boolean durable) {
        return "{\"t\":" + json(text) + ",\"st\":" + json(durable ? "durable" : "volatile") + "}";
    }

    private static String jsonList(List<String> values) {
        return values.stream().map(RecoveryLab::json).collect(Collectors.joining(",", "[", "]"));
    }

    private static String json(String text) {
        StringBuilder out = new StringBuilder("\"");
        for (char c : text.toCharArray()) {
            if (c == '"' || c == '\\') {
                out.append('\\').append(c);
            } else if (c < 32 || c > 126) {
                out.append(String.format("\\u%04x", (int) c));
            } else {
                out.append(c);
            }
        }
        return out.append('"').toString();
    }
}
