package lite.sqlite.server.storage.record;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import lite.sqlite.server.storage.Block;
import lite.sqlite.server.storage.Page;
import lite.sqlite.server.storage.record.PageLog.Op;

/**
 * FR-005, research R-5: a page changes only together with a logged change, so replaying the log from
 * any earlier state of the page gives the same bytes. That is what lets recovery trust a slot number.
 */
@DisplayName("Record page replay")
class RecordPageReplayTest {

    private static final int SEEDS = 200;
    private static final int OPERATIONS = 150;
    private static final Block BLOCK = new Block("t.tbl", 0);

    private record Change(Op op, int slot, byte[] row, long lsn) {}

    /** Narrow rows (up to 260 B) fill a page with many slots; wide ones (up to 3 KB) fill it with one or two. */
    private static Schema schema(int names) {
        Schema schema = new Schema();
        schema.addColumn("id", DataType.INTEGER);
        for (int i = 0; i < names; i++) {
            schema.addColumn("name" + i, DataType.VARCHAR, 255);
        }
        return schema;
    }

    private static byte[] bytes(Page page) {
        byte[] out = new byte[Page.PAGE_SIZE];
        page.read(0, out);
        return out;
    }

    private static Object[] row(Random random, int names) {
        Object[] row = new Object[1 + names];
        row[0] = random.nextInt();
        for (int i = 1; i <= names; i++) {
            row[i] = "x".repeat(random.nextInt(256));
        }
        return row;
    }

    /** Whether a row of {@code size} bytes can really be inserted, in the next slot or after a slot reset. */
    private static boolean inserts(byte[] image, int slots, int size) {
        for (int slot : new int[] {slots, 0}) {
            try {
                new SlottedRecordPage(new Page(image.clone()), null, BLOCK, null).redo(Op.INSERT, slot, new byte[size], 1);
                return true;
            } catch (IllegalStateException wrongSlotOrNoRoom) {
                // try the other slot
            }
        }
        return false;
    }

    @Test
    @DisplayName("replaying the logged changes from any earlier state gives the same page; failures and checks change no byte")
    void replayGivesTheSameBytes() {
        int failures = 0;
        int resets = 0;
        for (int seed = 0; seed < SEEDS; seed++) {
            Random random = new Random(seed);
            int names = seed % 2 == 0 ? 1 : 12;
            Page page = new Page();
            List<Change> changes = new ArrayList<>();
            List<byte[]> states = new ArrayList<>(); // states.get(n) = the page after n changes
            List<byte[]> announced = new ArrayList<>(); // the page when beforeChange was called
            PageLog log = new PageLog() {
                @Override
                public void beforeChange(Block block) {
                    announced.add(bytes(page));
                }

                @Override
                public long logChange(Block block, Op op, int slot, byte[] rowBytes) {
                    changes.add(new Change(op, slot, rowBytes, changes.size() + 1));
                    return changes.size();
                }
            };
            states.add(bytes(page));
            // Delete-heavy phases empty the page, insert-heavy ones fill it.
            for (int i = 0; i < OPERATIONS; i++) {
                boolean filling = (i / 30) % 2 == 0;
                SlottedRecordPage view = new SlottedRecordPage(page, schema(names), BLOCK, null, log);
                int slots = view.getRecordCount();
                byte[] before = bytes(page);
                String at = "seed " + seed + ", operation " + i;

                Object[] candidate = row(random, names);
                boolean fits = view.canFit(candidate);
                view.largestRowThatFits();
                view.getAllRecords();
                assertArrayEquals(before, bytes(page), at + ": a read-only call changed the page");

                int changesBefore = changes.size();
                boolean done;
                int dice = random.nextInt(10);
                if (dice < (filling ? 7 : 1)) {
                    done = view.insert(candidate);
                    assertEquals(fits, done, at + ": canFit and insert disagree");
                } else if (dice < 8) {
                    done = view.delete(random.nextInt(slots + 2) - 1);
                } else {
                    done = view.update(random.nextInt(slots + 2) - 1, row(random, names));
                }

                assertEquals(done ? 1 : 0, changes.size() - changesBefore, at + ": one record per change");
                assertEquals(changes.size(), announced.size(), at + ": beforeChange once per change, never for a failure");
                if (done) {
                    assertArrayEquals(before, announced.get(announced.size() - 1), at + ": beforeChange came too late to copy the page");
                }
                if (done) {
                    states.add(bytes(page));
                    Change last = changes.get(changes.size() - 1);
                    resets += last.op == Op.INSERT && last.slot == 0 && slots > 0 ? 1 : 0;
                } else {
                    failures++;
                    assertArrayEquals(before, bytes(page), at + ": a failed operation changed the page");
                }
            }

            for (int from : new int[] {0, random.nextInt(changes.size() + 1), changes.size()}) {
                Page target = new Page(states.get(from).clone());
                SlottedRecordPage replayed = new SlottedRecordPage(target, null, BLOCK, null);
                for (Change c : changes.subList(from, changes.size())) {
                    replayed.redo(c.op, c.slot, c.row, c.lsn);
                }
                assertArrayEquals(states.get(changes.size()), bytes(target), "seed " + seed + ", replayed from change " + from);
            }
        }
        assertTrue(failures > 100, "only " + failures + " failing operations: the rule is barely tested");
        assertTrue(resets > 0, "no insert ever restarted the slots of an emptied page");
    }

    @Test
    @DisplayName("a change that would land in another slot, or has nothing to change, is refused")
    void mismatchIsRefused() {
        byte[] row = {0, 0, 0, 1, 1, 'a'};
        Page page = new Page();
        SlottedRecordPage view = new SlottedRecordPage(page, null, BLOCK, null);
        view.redo(Op.INSERT, 0, row, 10);
        assertEquals(10, page.getLong(Page.PAGE_LSN_OFFSET));

        byte[] before = bytes(page);
        String message = assertThrows(IllegalStateException.class, () -> view.redo(Op.INSERT, 5, row, 20)).getMessage();
        assertTrue(message.contains("t.tbl") && message.contains("slot 5"), message);
        assertThrows(IllegalStateException.class, () -> view.redo(Op.UPDATE, 3, row, 20));
        assertThrows(IllegalStateException.class, () -> view.redo(Op.DELETE, 3, null, 20));
        assertArrayEquals(before, bytes(page), "a refused change must leave the page as it was");
        view.redo(Op.INSERT, 1, row, 30);
        view.redo(Op.DELETE, 1, null, 40);
        assertThrows(IllegalStateException.class, () -> view.redo(Op.DELETE, 1, null, 50), "the row is already gone");
        assertThrows(IllegalStateException.class, () -> view.redo(Op.INSERT, 2, new byte[Page.PAGE_SIZE], 50), "does not fit");
    }

    @Test
    @DisplayName("largestRowThatFits is exact: that size fits and one more byte does not")
    void largestRowIsExact() {
        int checked = 0;
        for (int seed = 0; seed < SEEDS; seed++) {
            Random random = new Random(seed);
            Page page = new Page();
            int names = seed % 2 == 0 ? 1 : 12;
            SlottedRecordPage view = new SlottedRecordPage(page, schema(names), BLOCK, null);
            for (int i = 0; i < 60; i++) {
                if (random.nextInt(3) > 0) {
                    view.insert(row(random, names));
                } else if (view.getRecordCount() > 0) {
                    view.delete(random.nextInt(view.getRecordCount()));
                }
                int largest = view.largestRowThatFits();
                if (largest < 0) {
                    continue;
                }
                checked++;
                byte[] before = bytes(page);
                assertTrue(inserts(before, view.getRecordCount(), largest), "seed " + seed + ": " + largest + " bytes should fit");
                assertFalse(inserts(before, view.getRecordCount(), largest + 1), "seed " + seed + ": " + (largest + 1) + " bytes should not fit");
            }
        }
        assertTrue(checked > 1_000);
    }

    @Test
    @DisplayName("a page whose rows are all deleted offers the same room as a new page")
    void emptiedPageIsAsGoodAsNew() {
        int wholePage = Page.PAGE_SIZE - 32 - 8; // page header and one slot
        Page page = new Page();
        SlottedRecordPage view = new SlottedRecordPage(page, schema(1), BLOCK, null);
        assertEquals(wholePage, view.largestRowThatFits());
        view.insert(new Object[] {1, "a"});
        view.insert(new Object[] {2, "b"});
        view.delete(0);
        view.delete(1); // two dead slots are too few for delete itself to compact
        assertEquals(2, view.getRecordCount(), "precondition: the dead slots are still there");

        assertEquals(wholePage, view.largestRowThatFits());
        assertTrue(inserts(bytes(page), 2, wholePage));
    }
}
