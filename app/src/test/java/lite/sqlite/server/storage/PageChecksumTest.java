package lite.sqlite.server.storage;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.ByteBuffer;
import java.util.Random;
import java.util.zip.CRC32C;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** T0.3 property tests for {@link Page#stampChecksum()} and {@link Page#verifyChecksum()}. */
@DisplayName("Page checksum (T0.3)")
class PageChecksumTest {

    private static final long SEED = 20261128L;

    private static Page randomPage(long seed) {
        byte[] bytes = new byte[Page.PAGE_SIZE];
        new Random(seed).nextBytes(bytes);
        return new Page(bytes);
    }

    private static byte[] bytesOf(Page page) {
        byte[] copy = new byte[Page.PAGE_SIZE];
        page.read(0, copy);
        return copy;
    }

    @Test
    @DisplayName("a stamped page verifies")
    void stampedPageVerifies() {
        Page page = randomPage(SEED);
        page.stampChecksum();
        assertTrue(page.verifyChecksum(), "seed " + SEED);
    }

    @Test
    @DisplayName("flipping any single byte of a stamped page is detected (all 4096 offsets)")
    void everySingleByteFlipIsDetected() {
        Page page = randomPage(SEED);
        page.stampChecksum();
        byte[] good = bytesOf(page);
        for (int offset = 0; offset < Page.PAGE_SIZE; offset++) {
            byte[] bad = good.clone();
            bad[offset] ^= 0x01;
            assertFalse(new Page(bad).verifyChecksum(), "flip at offset " + offset + " not detected, seed " + SEED);
        }
    }

    @Test
    @DisplayName("an all-zero page counts as new and verifies")
    void allZeroPageVerifies() {
        assertTrue(new Page(new byte[Page.PAGE_SIZE]).verifyChecksum());
    }

    @Test
    @DisplayName("a page that is all zero except its checksum field does not verify")
    void zeroPageWithGarbageChecksumFails() {
        byte[] bytes = new byte[Page.PAGE_SIZE];
        bytes[Page.CHECKSUM_OFFSET] = 0x7F;
        assertFalse(new Page(bytes).verifyChecksum());
    }

    @Test
    @DisplayName("stamp changes only bytes 16-19; verify changes nothing")
    void stampTouchesOnlyTheChecksumField() {
        Page page = randomPage(SEED);
        byte[] before = bytesOf(page);
        page.stampChecksum();
        byte[] stamped = bytesOf(page);
        for (int i = 0; i < Page.PAGE_SIZE; i++) {
            if (i < Page.CHECKSUM_OFFSET || i >= Page.CHECKSUM_OFFSET + 4) {
                assertEquals(before[i], stamped[i], "stamp changed byte " + i);
            }
        }
        page.verifyChecksum();
        assertArrayEquals(stamped, bytesOf(page), "verify changed the page");
    }

    @Test
    @DisplayName("on-disk format: the field holds CRC32C of the page with the field zeroed (big-endian int)")
    void storedValueIsCrc32cWithFieldZeroed() {
        Page page = randomPage(SEED);
        page.stampChecksum();
        byte[] bytes = bytesOf(page);
        int stored = ByteBuffer.wrap(bytes).getInt(Page.CHECKSUM_OFFSET);
        for (int i = 0; i < 4; i++) {
            bytes[Page.CHECKSUM_OFFSET + i] = 0;
        }
        CRC32C crc = new CRC32C();
        crc.update(bytes);
        assertEquals((int) crc.getValue(), stored);
    }

    @Test
    @DisplayName("stamping twice gives the same value (the old checksum is not part of the input)")
    void stampIsIdempotent() {
        Page page = randomPage(SEED);
        page.stampChecksum();
        byte[] once = bytesOf(page);
        page.stampChecksum();
        assertArrayEquals(once, bytesOf(page));
    }
}
