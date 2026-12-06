package lite.sqlite.testing;

import java.util.Arrays;

import lite.sqlite.server.storage.Page;

/** Damages table files for tests that need a page the checksum accepts but the decoder cannot read. */
public final class PageDamage {

    private PageDamage() {
    }

    /**
     * Points the first slot of {@code blockNum} past the end of the page, then restamps the page.
     * The checksum then matches, so only record decoding can notice the damage.
     */
    public static void breakFirstSlot(byte[] tableFile, int blockNum) {
        int start = blockNum * Page.PAGE_SIZE;
        byte[] block = Arrays.copyOfRange(tableFile, start, start + Page.PAGE_SIZE);
        Page page = new Page(block); // wraps the array, so both calls below change `block`
        // The slot directory starts after the 32-byte page header; each slot is (offset:int, length:int).
        page.setInt(32, Page.PAGE_SIZE + 1000);
        page.stampChecksum();
        System.arraycopy(block, 0, tableFile, start, Page.PAGE_SIZE);
    }
}
