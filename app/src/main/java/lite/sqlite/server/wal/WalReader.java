package lite.sqlite.server.wal;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import lite.sqlite.server.storage.io.FileIO;

/**
 * Reads {@code wal.log} from the start and stops at the first record that is not whole and intact
 * (contracts/wal-log-format.md, reader rules). A torn tail is the normal result of a crash, so it
 * ends the log quietly; only a record with a valid CRC that is not a v1 record throws.
 *
 * <p>Reads the whole file into memory. Fine while the log is never cut (no checkpoint, D-014).
 */
public final class WalReader {

    /** Every intact record in order, and the offset just past the last one. */
    public record Result(List<WalEntry> entries, long validEnd) {}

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
        return new Result(Collections.unmodifiableList(entries), offset);
    }

    public static List<WalEntry> readAll(FileIO file) throws IOException {
        return read(file).entries();
    }
}
