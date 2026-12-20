package lite.sqlite.server.storage.table;

import java.util.Arrays;

/**
 * For each block of one table, the largest row that fits in it, so an INSERT finds a page without
 * reading the others (D-028). In memory only, built when the table opens.
 *
 * <p>A hint: the page decides. An entry that is too high costs the INSERT one extra page read, one
 * that is too low leaves space unused; neither can lose a row. That is why it needs no logging.
 */
final class FreeSpaceMap {

    /** For a page that could not be read: an INSERT will try it, and report what is wrong with it. */
    static final int UNKNOWN = Integer.MAX_VALUE;

    private int[] freeBytes = new int[16];
    private int blocks;

    /** First block that may have room for a row of {@code rowBytes}, or -1. */
    int find(int rowBytes) {
        for (int block = 0; block < blocks; block++) {
            if (freeBytes[block] >= rowBytes) {
                return block;
            }
        }
        return -1;
    }

    void set(int block, int largestRow) {
        if (block >= freeBytes.length) {
            freeBytes = Arrays.copyOf(freeBytes, Math.max(block + 1, freeBytes.length * 2));
        }
        freeBytes[block] = largestRow;
        blocks = Math.max(blocks, block + 1);
    }

    int get(int block) {
        return freeBytes[block];
    }
}
