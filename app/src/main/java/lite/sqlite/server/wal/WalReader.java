package lite.sqlite.server.wal;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import lite.sqlite.server.storage.io.FileIO;

/**
 * Reads {@code wal.log} from the start and stops at the first record that is not whole and intact.
 * What follows that point decides what it is (data-model.md "Log file check", D-026):
 * <ul>
 *   <li>CLEAN: nothing follows.
 *   <li>UNFINISHED: at most one intact COMMIT follows. A power cut during the last write can do that,
 *       because the disk may keep later sectors of a write and lose earlier ones. The tail is cut.
 *   <li>DAMAGED: two or more intact COMMITs follow. A crash cannot explain it: the log was damaged and
 *       those commits were acknowledged. Opening refuses.
 * </ul>
 * A record with a valid CRC that is not a v1 record throws.
 *
 * <p>Reads the whole file into memory. Fine while the log is never cut (no checkpoint, D-014).
 */
public final class WalReader {

    public enum State { CLEAN, UNFINISHED, DAMAGED }

    /**
     * Every intact record before the first bad one, in order, and the offset just past the last of them,
     * which is also where the bad record starts. {@code commitsAfter} counts the intact COMMITs found
     * past that point.
     */
    public record Result(List<WalEntry> entries, long validEnd, State state, int commitsAfter) {}

    private WalReader() {
    }

    public static Result read(FileIO file) throws IOException {
        long size = file.size();
        if (size > Integer.MAX_VALUE) {
            throw new IOException("wal.log larger than 2 GiB is not supported: " + size + " bytes");
        }
        byte[] log = new byte[(int) size];
        ByteBuffer dst = ByteBuffer.wrap(log);
        while (dst.hasRemaining()) {
            if (file.read(dst.position(), dst) < 0) {
                break;
            }
        }

        return parse(log);
    }

    /** The reader rules applied to log bytes already in memory. */
    public static Result parse(byte[] log) {
        List<WalEntry> entries = new ArrayList<>();
        int offset = 0;
        while (true) {
            WalCodec.Decoded d = WalCodec.decode(log, offset);
            if (d == null) {
                break;
            }
            offset += d.size();
            entries.add(new WalEntry(offset, d.record()));
        }
        int commitsAfter = offset == log.length ? 0 : commitsAfter(log, offset);
        State state = offset == log.length ? State.CLEAN : commitsAfter >= 2 ? State.DAMAGED : State.UNFINISHED;
        return new Result(Collections.unmodifiableList(entries), offset, state, commitsAfter);
    }

    /**
     * Intact COMMITs after the bad record at {@code bad}. Its length cannot be trusted, so every offset
     * is tried (research R-3). A random match needs a valid length and CRC: about 1 in 4 billion.
     */
    private static int commitsAfter(byte[] log, int bad) {
        int commits = 0;
        for (int at = bad + 1; at + WalCodec.HEADER <= log.length; at++) {
            WalCodec.Decoded d;
            try {
                d = WalCodec.decode(log, at);
            } catch (IllegalStateException notARecord) {
                d = null; // a CRC that matched by chance over bytes that are not a record
            }
            if (d != null) {
                commits += d.record() instanceof WalRecord.Commit ? 1 : 0;
                at += d.size() - 1;
            }
        }
        return commits;
    }

    public static List<WalEntry> readAll(FileIO file) throws IOException {
        return read(file).entries();
    }
}
