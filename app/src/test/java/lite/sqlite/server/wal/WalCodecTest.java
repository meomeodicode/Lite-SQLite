package lite.sqlite.server.wal;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.nio.ByteBuffer;
import java.util.List;
import java.util.zip.CRC32C;

import org.junit.jupiter.api.Test;

import lite.sqlite.server.wal.WalRecord.Commit;
import lite.sqlite.server.wal.WalRecord.PageChange;

/** One record at a time against contracts/wal-log-format.md. Torn logs: WalCodecPropertyTest (US2). */
class WalCodecTest {

    @Test
    void everyRecordTypeRoundTrips() {
        List<WalRecord> records = List.of(
                PageChange.insert(7, "users.tbl", 3, 0, new byte[] {1, 2, 3}),
                PageChange.update(7, "users.tbl", 3, 0, new byte[] {9}),
                PageChange.delete(8, "orders.tbl", 0, 41),
                new Commit(8));
        for (WalRecord r : records) {
            byte[] bytes = WalCodec.encode(r);
            WalCodec.Decoded d = WalCodec.decode(bytes, 0);
            assertEquals(r, d.record(), "round trip of " + r);
            assertEquals(bytes.length, d.size());
        }
    }

    @Test
    void commitIsSeventeenBytes() {
        assertEquals(17, WalCodec.encode(new Commit(1)).length, "8 header + 1 type + 8 statement id");
    }

    @Test
    void layoutMatchesTheContract() {
        byte[] bytes = WalCodec.encode(PageChange.insert(5, "t.tbl", 2, 1, new byte[] {42}));
        ByteBuffer b = ByteBuffer.wrap(bytes);
        int length = b.getInt(0);
        assertEquals(bytes.length - 8, length, "length counts type + body");
        assertEquals(1, b.get(8), "INSERT type code");
        assertEquals(5L, b.getLong(9));
        assertEquals(5, b.getShort(17), "file name length");
        CRC32C crc = new CRC32C();
        crc.update(bytes, 0, 4);
        crc.update(bytes, 8, bytes.length - 8);
        assertEquals((int) crc.getValue(), b.getInt(4), "CRC covers length and body, not itself");
    }

    @Test
    void flippedByteIsNotARecord() {
        byte[] bytes = WalCodec.encode(PageChange.insert(5, "t.tbl", 2, 1, new byte[] {42}));
        bytes[bytes.length - 1] ^= 0x10;
        assertNull(WalCodec.decode(bytes, 0));
    }

    @Test
    void unknownTypeWithValidCrcFailsClosed() {
        byte[] bytes = WalCodec.encode(new Commit(3));
        bytes[8] = 99;
        CRC32C crc = new CRC32C();
        crc.update(bytes, 0, 4);
        crc.update(bytes, 8, bytes.length - 8);
        ByteBuffer.wrap(bytes).putInt(4, (int) crc.getValue());

        assertThrows(IllegalStateException.class, () -> WalCodec.decode(bytes, 0),
                "a valid CRC means we wrote it: an unknown type is a newer format, not a torn write");
    }

    @Test
    void fileNamesThatDifferOnlyInNonAsciiCharactersStayDifferent() {
        for (String file : List.of("caf\u00e9.tbl", "caf\u00fc.tbl", "\u6e29\u5ea6.tbl")) {
            WalRecord r = PageChange.delete(1, file, 0, 0);
            assertEquals(r, WalCodec.decode(WalCodec.encode(r), 0).record(), "the log must keep " + file);
        }
    }

    @Test
    void asciiFileNameKeepsItsSliceABytes() {
        byte[] bytes = WalCodec.encode(PageChange.delete(1, "users.tbl", 0, 0));
        byte[] name = java.util.Arrays.copyOfRange(bytes, 19, 19 + 9); // after the u16 length at 17
        assertEquals("users.tbl", new String(name, java.nio.charset.StandardCharsets.US_ASCII));
        assertEquals(9, ByteBuffer.wrap(bytes).getShort(17));
    }

    /** No real record is longer than MAX_LENGTH, so such a length ends the log even under a valid CRC. */
    @Test
    void lengthPastTheLargestRecordIsNotARecord() {
        int length = WalCodec.MAX_LENGTH + 1;
        ByteBuffer b = ByteBuffer.allocate(WalCodec.HEADER + length);
        b.putInt(length).putInt(0).put((byte) 1).putLong(7);
        byte[] bytes = b.array();
        CRC32C crc = new CRC32C();
        crc.update(bytes, 0, 4);
        crc.update(bytes, WalCodec.HEADER, length);
        b.putInt(4, (int) crc.getValue());

        assertNull(WalCodec.decode(bytes, 0));
    }
}
