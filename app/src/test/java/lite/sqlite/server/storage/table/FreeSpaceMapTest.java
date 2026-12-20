package lite.sqlite.server.storage.table;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import lite.sqlite.server.storage.BasicFileManager;
import lite.sqlite.server.storage.Block;
import lite.sqlite.server.storage.Page;
import lite.sqlite.server.storage.buffer.BufferPool;
import lite.sqlite.server.storage.record.DataType;
import lite.sqlite.server.storage.record.Record;
import lite.sqlite.server.storage.record.Schema;
import lite.sqlite.server.storage.record.SlottedRecordPage;
import lite.sqlite.server.wal.StatementContext;
import lite.sqlite.server.wal.WalWriter;
import lite.sqlite.testing.RecordingIO;
import lite.sqlite.testing.RecordingIO.Op;
import lite.sqlite.testing.SimulatedDisk;

/**
 * D-028, FR-008: INSERT finds its page through an in-memory map that is only a hint. The map must see
 * committed rows that are not on disk yet, and a wrong entry must never lose or refuse a row.
 */
@DisplayName("Free-space map")
class FreeSpaceMapTest {

    private static final String PAD = "x".repeat(200);

    @TempDir
    Path dir;

    private SimulatedDisk disk; // it never calls the real fsync, so thousands of commits stay fast
    private RecordingIO io;
    private BasicFileManager files;
    private WalWriter wal;
    private BufferPool pool;
    private Table table;

    @BeforeEach
    void setUp() throws IOException {
        disk = new SimulatedDisk();
        io = new RecordingIO(disk);
        files = new BasicFileManager(dir.toFile(), null, io);
        wal = WalWriter.open(io, dir.resolve(WalWriter.FILE_NAME));
        pool = new BufferPool(50, files, wal);
        Schema schema = new Schema();
        schema.addColumn("id", DataType.INTEGER, 0);
        schema.addColumn("pad", DataType.VARCHAR, 255);
        table = new Table(schema, pool, "t", files);
        files.initializePhysicalTable(table);
        table.buildFreeSpaceMap();
        io.clear();
    }

    @AfterEach
    void tearDown() throws IOException {
        disk.crash(); // releases the file handles
    }

    private StatementContext statement() {
        return new StatementContext(wal, pool, table::refreshFreeSpace);
    }

    private RecordId insert(int id, String pad) throws IOException {
        StatementContext statement = statement();
        RecordId at = table.insertRecord(new Record(new Object[] {id, pad}), statement);
        statement.commit();
        return at;
    }

    private void deleteAllIn(int blockNum, StatementContext statement) throws IOException {
        Block block = new Block("t.tbl", blockNum);
        Page page = pool.pinBlock(block);
        try {
            SlottedRecordPage rows = new SlottedRecordPage(page, table.getSchema(), block, pool, statement);
            rows.getAllRecords().forEach(row -> rows.delete(row.getSlot()));
        } finally {
            pool.unpinBlock(block);
        }
    }

    private List<Integer> ids() {
        List<Integer> ids = new ArrayList<>();
        table.iterator().forEachRemaining(row -> ids.add((Integer) row.getValues()[0]));
        ids.sort(Comparator.naturalOrder());
        return ids;
    }

    private int blocks() throws IOException {
        return files.getBlockCount("t.tbl");
    }

    private void assertMapMatchesPages() throws IOException {
        for (int i = 0; i < blocks(); i++) {
            Block block = new Block("t.tbl", i);
            Page page = pool.pinBlock(block);
            try {
                assertEquals(new SlottedRecordPage(page, table.getSchema(), block, pool).largestRowThatFits(),
                        table.freeSpaceMap().get(i), "entry of block " + i);
            } finally {
                pool.unpinBlock(block);
            }
        }
    }

    /** Fills {@code count} blocks; returns the next free id. */
    private int fillBlocks(int count) throws IOException {
        int id = 1;
        while (insert(id, PAD).getBlockId().getBlockNum() < count) {
            id++;
        }
        return id + 1;
    }

    @Test
    @DisplayName("many inserts with no data page written: every row is there and blocks fill up")
    void insertsSeeRowsThatAreNotOnDisk() throws IOException {
        int count = 190; // 19 rows of 205 bytes plus a slot fit in a page
        List<Integer> expected = new ArrayList<>();
        for (int id = 0; id < count; id++) {
            insert(id, PAD);
            expected.add(id);
        }

        assertEquals(expected, ids());
        assertEquals(10, blocks(), "blocks were left partly empty or overfilled");
        // Each block is written once, as zeros when it is added; the rows are only in the pool and the log.
        assertEquals(9, io.count("t.tbl", Op.WRITE), "precondition: no page with rows was written");
        assertMapMatchesPages();
    }

    @Test
    @DisplayName("space freed by DELETE is used again")
    void freedSpaceIsReused() throws IOException {
        int next = fillBlocks(3);
        int before = blocks();
        StatementContext delete = statement();
        deleteAllIn(1, delete);
        delete.commit();

        assertEquals(1, insert(next, PAD).getBlockId().getBlockNum());
        assertEquals(before, blocks());
        assertMapMatchesPages();
    }

    @Test
    @DisplayName("after an abort the map matches the restored pages")
    void abortRestoresTheEntries() throws IOException {
        fillBlocks(2);
        List<Integer> before = ids();
        StatementContext delete = statement();
        deleteAllIn(0, delete);
        delete.abort();

        assertEquals(before, ids());
        assertMapMatchesPages();
    }

    @Test
    @DisplayName("an entry that is too high: the page refuses, the entry is corrected, the row goes elsewhere")
    void entryTooHigh() throws IOException {
        int next = fillBlocks(2);
        List<Integer> expected = ids();
        expected.add(next);
        table.freeSpaceMap().set(0, Page.PAGE_SIZE);
        table.freeSpaceMap().set(1, FreeSpaceMap.UNKNOWN);

        assertEquals(2, insert(next, PAD).getBlockId().getBlockNum());

        assertEquals(expected, ids());
        assertMapMatchesPages();
    }

    @Test
    @DisplayName("entries that are too low: the row goes into a new block, none is refused or lost")
    void entriesTooLow() throws IOException {
        insert(1, PAD);
        table.freeSpaceMap().set(0, 0);

        assertEquals(1, insert(2, PAD).getBlockId().getBlockNum());
        assertEquals(List.of(1, 2), ids());
    }

    @Test
    @DisplayName("a map built on open gives the same entries as one kept up to date")
    void builtMapEqualsMaintainedMap() throws IOException {
        fillBlocks(3);
        table.buildFreeSpaceMap();
        assertMapMatchesPages();
    }

    @Test
    @DisplayName("a row too large for any page is refused without adding a block")
    void rowTooLargeAddsNoBlock() throws IOException {
        Schema wide = new Schema();
        Object[] row = new Object[16];
        for (int i = 0; i < row.length; i++) {
            wide.addColumn("c" + i, DataType.VARCHAR, 255);
            row[i] = "x".repeat(255);
        }
        Table wideTable = new Table(wide, pool, "wide", files);
        files.initializePhysicalTable(wideTable);
        wideTable.buildFreeSpaceMap();

        assertThrows(IllegalArgumentException.class, () -> wideTable.insertRecord(new Record(row), statement()));

        assertEquals(1, files.getBlockCount("wide.tbl"));
    }

    @Test
    @DisplayName("SC-009: after 10,000 inserts, an INSERT reads at most one page that is not in memory")
    void insertIntoALargeTableReadsOnePage() throws IOException {
        for (int id = 0; id < 10_000; id++) {
            insert(id, "name-" + id);
        }
        assertTrue(blocks() > 50, "precondition: the table is larger than the pool, blocks: " + blocks());

        int missesBefore = pool.getMisses();
        insert(10_000, "last");

        assertTrue(pool.getMisses() - missesBefore <= 1, "pages read: " + (pool.getMisses() - missesBefore));
    }
}
