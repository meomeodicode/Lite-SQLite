package lite.sqlite.server.wal;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;

import org.junit.jupiter.api.Test;

import lite.sqlite.server.wal.WalRecord.Commit;
import lite.sqlite.server.wal.WalRecord.PageChange;

/**
 * US2, SC-003: for random record sequences, reading back returns exactly what was written; when the
 * last record is cut at any byte or has any one byte flipped, the reader returns exactly the records
 * before it and does not throw. Seeded: a failing seed is printed and becomes a regression test.
 */
class WalCodecPropertyTest {

    private static final int SEEDS = 200;

    @Test
    void readBackEqualsWrittenAndDamagedTailYieldsThePrefix() {
        for (int seed = 0; seed < SEEDS; seed++) {
            try {
                checkSeed(seed);
            } catch (AssertionError e) {
                throw new AssertionError("failing seed " + seed + ": " + e.getMessage(), e);
            }
        }
    }

    @Test
    void zeroFilledTailEndsTheLog() {
        List<WalRecord> records = randomRecords(new Random(7));
        byte[] log = concat(records);
        byte[] withZeros = Arrays.copyOf(log, log.length + 4096);

        WalReader.Result r = WalReader.parse(withZeros);

        assertEquals(records, recordsOf(r));
        assertEquals(log.length, r.validEnd());
    }

    private static void checkSeed(int seed) {
        Random random = new Random(seed);
        List<WalRecord> records = randomRecords(random);
        byte[] log = concat(records);
        int lastStart = log.length - WalCodec.encode(records.get(records.size() - 1)).length;
        List<WalRecord> prefix = records.subList(0, records.size() - 1);

        WalReader.Result whole = WalReader.parse(log);
        assertEquals(records, recordsOf(whole), "round trip");
        assertEquals(log.length, whole.validEnd());
        assertEquals(log.length, whole.entries().get(whole.entries().size() - 1).lsn(), "LSN = end offset");

        for (int cut = lastStart; cut < log.length; cut++) {
            WalReader.Result r = WalReader.parse(Arrays.copyOf(log, cut));
            assertEquals(prefix, recordsOf(r), "cut at " + cut);
            assertEquals(lastStart, r.validEnd(), "validEnd after cut at " + cut);
        }
        for (int at = lastStart; at < log.length; at++) {
            byte[] flipped = log.clone();
            flipped[at] ^= (byte) (1 + random.nextInt(255));
            WalReader.Result r = WalReader.parse(flipped);
            assertEquals(prefix, recordsOf(r), "flipped byte " + at);
        }
    }

    private static List<WalRecord> randomRecords(Random random) {
        int n = 1 + random.nextInt(20);
        List<WalRecord> out = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            long stmt = random.nextInt(1000);
            String file = "t" + random.nextInt(5) + ".tbl";
            int block = random.nextInt(100);
            int slot = random.nextInt(200);
            byte[] row = new byte[random.nextInt(120)];
            random.nextBytes(row);
            out.add(switch (random.nextInt(4)) {
                case 0 -> PageChange.insert(stmt, file, block, slot, row);
                case 1 -> PageChange.update(stmt, file, block, slot, row);
                case 2 -> PageChange.delete(stmt, file, block, slot);
                default -> new Commit(stmt);
            });
        }
        return out;
    }

    private static byte[] concat(List<WalRecord> records) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (WalRecord r : records) {
            out.writeBytes(WalCodec.encode(r));
        }
        return out.toByteArray();
    }

    private static List<WalRecord> recordsOf(WalReader.Result r) {
        return r.entries().stream().map(WalEntry::record).toList();
    }
}
