package lite.sqlite.server.queryengine;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.File;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import lite.sqlite.server.storage.Page;
import lite.sqlite.server.storage.io.FileIO;
import lite.sqlite.server.storage.io.RandomAccessFileIO;
import lite.sqlite.server.wal.WalEntry;
import lite.sqlite.server.wal.WalReader;
import lite.sqlite.server.wal.WalRecord.Commit;
import lite.sqlite.server.wal.WalRecord.PageChange;
import lite.sqlite.server.wal.WalRecord.Type;

/**
 * US1-3, FR-004: every logged change names the file, block and slot it touched, and every page
 * carries the LSN of its last logged change. Rows span two blocks, so a record that always said
 * block 0, or a page LSN that is never stamped, fails.
 */
@DisplayName("WAL records match page changes")
class WalRecordsE2ETest {

    private static final String PAD = "x".repeat(200);

    @TempDir
    Path tempDir;

    @Test
    void recordsNameFileBlockSlotAndPagesCarryTheirLsn() throws IOException {
        File dbDirectory = tempDir.resolve("database").toFile();
        Path tbl = dbDirectory.toPath().resolve("t.tbl");
        QueryEngineImpl engine = new QueryEngineImpl(dbDirectory);
        ok(engine, "CREATE TABLE t (id INTEGER, pad VARCHAR(255))");
        int rows = 0;
        while (Files.size(tbl) <= Page.PAGE_SIZE) {
            rows++;
            ok(engine, "INSERT INTO t (id, pad) VALUES (" + rows + ", '" + PAD + "')");
        }
        int idInBlock1 = rows; // the INSERT that grew the file landed in block 1
        ok(engine, "UPDATE t SET pad = 'u' WHERE id = " + idInBlock1);
        ok(engine, "DELETE FROM t WHERE id = 1");
        engine.close();

        List<WalEntry> log = readLog(dbDirectory.toPath().resolve("wal.log"));
        byte[] file = Files.readAllBytes(tbl);

        Map<Integer, int[]> insertedAt = new HashMap<>(); // id -> {block, slot}
        Map<Integer, Long> lastLsnPerBlock = new HashMap<>();
        Set<Long> committed = new HashSet<>();
        PageChange update = null;
        PageChange delete = null;
        for (WalEntry e : log) {
            if (e.record() instanceof Commit c) {
                committed.add(c.statementId());
                continue;
            }
            PageChange p = (PageChange) e.record();
            assertEquals("t.tbl", p.file());
            lastLsnPerBlock.put(p.block(), e.lsn());
            switch (p.type()) {
                case INSERT -> insertedAt.put(idOf(p.bytes()), new int[] {p.block(), p.slot()});
                case UPDATE -> update = p;
                case DELETE -> delete = p;
                default -> throw new AssertionError(p);
            }
        }

        assertEquals(rows, insertedAt.size(), "one INSERT record per row");
        Set<Integer> blocks = new HashSet<>();
        for (Map.Entry<Integer, int[]> row : insertedAt.entrySet()) {
            int[] at = row.getValue();
            blocks.add(at[0]);
            if (row.getKey() != 1) { // row 1 is deleted below
                assertEquals(row.getKey(), idAt(file, at[0], at[1]),
                        "INSERT record for id " + row.getKey() + " names the wrong block/slot");
            }
        }
        assertEquals(Set.of(0, 1), blocks, "precondition: rows in two blocks");

        assertNotNull(update, "UPDATE logged");
        assertEquals(idInBlock1, idOf(update.bytes()));
        assertEquals(insertedAt.get(idInBlock1)[0], update.block());
        assertEquals(insertedAt.get(idInBlock1)[1], update.slot());
        assertNotNull(delete, "DELETE logged");
        assertEquals(insertedAt.get(1)[0], delete.block());
        assertEquals(insertedAt.get(1)[1], delete.slot());
        assertEquals(Type.DELETE, delete.type());

        for (WalEntry e : log) {
            assertTrue(committed.contains(e.record().statementId()),
                    "every logged statement committed: " + e.record());
        }
        for (Map.Entry<Integer, Long> b : lastLsnPerBlock.entrySet()) {
            long pageLsn = ByteBuffer.wrap(file).getLong(b.getKey() * Page.PAGE_SIZE + Page.PAGE_LSN_OFFSET);
            assertEquals(b.getValue(), pageLsn, "pageLSN of block " + b.getKey());
        }
    }

    private static void ok(QueryEngineImpl engine, String sql) {
        assertNull(engine.doUpdate(sql).getErrorMessage(), sql);
    }

    private static List<WalEntry> readLog(Path wal) throws IOException {
        try (FileIO f = RandomAccessFileIO.PROVIDER.open(wal)) {
            return WalReader.readAll(f);
        }
    }

    /** The schema's first column is an INTEGER, so a serialized row starts with the id. */
    private static int idOf(byte[] row) {
        return ByteBuffer.wrap(row).getInt(0);
    }

    /** Reads the id of the row at {@code slot} of {@code block}: slot directory after the 32-byte header. */
    private static int idAt(byte[] file, int block, int slot) {
        ByteBuffer page = ByteBuffer.wrap(file, block * Page.PAGE_SIZE, Page.PAGE_SIZE).slice();
        int recordOffset = page.getInt(32 + slot * 8);
        return page.getInt(recordOffset);
    }
}
