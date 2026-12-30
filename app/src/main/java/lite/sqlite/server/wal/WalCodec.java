package lite.sqlite.server.wal;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.function.UnaryOperator;
import java.util.zip.CRC32C;

import lite.sqlite.server.storage.Page;

import lite.sqlite.server.wal.WalRecord.Commit;
import lite.sqlite.server.wal.WalRecord.PageChange;
import lite.sqlite.server.wal.WalRecord.Type;

/**
 * Encodes and decodes one log record (contracts/wal-log-format.md, format v1):
 *
 * <pre>
 * length:i32 | crc:i32 | type:u8 | statementId:i64 | body
 * body (DELETE)         = fileLen:u16 | file (UTF-8) | block:i32 | slot:i32
 * body (INSERT, UPDATE) = DELETE body | bytesLen:i32 | bytes
 * </pre>
 *
 * File names were US-ASCII in slice A; ASCII names have the same bytes in UTF-8, so its logs still read.
 *
 * {@code length} counts type + statementId + body. The CRC32C covers the 4 length bytes and
 * everything after the CRC, so a torn length is caught too.
 */
public final class WalCodec {

    /** length + crc. */
    static final int HEADER = 8;
    /** Smallest {@code length}: type + statementId (a COMMIT). */
    static final int MIN_LENGTH = 1 + 8;
    /**
     * Largest {@code length}: an INSERT with the longest file name and a row as large as a page. A
     * larger value is never a record, which keeps the scan past damage (WalReader) cheap.
     */
    static final int MAX_LENGTH = MIN_LENGTH + 2 + 0xFFFF + 4 + 4 + 4 + Page.PAGE_SIZE;

    /** A decoded record and how many bytes it took. */
    public record Decoded(WalRecord record, int size) {}

    private WalCodec() {
    }

    public static byte[] encode(WalRecord r) {
        byte[] file = r instanceof PageChange p ? p.file().getBytes(StandardCharsets.UTF_8) : null;
        if (file != null && file.length > 0xFFFF) {
            throw new IllegalArgumentException("file name too long: " + file.length);
        }
        int length = MIN_LENGTH;
        if (r instanceof PageChange p) {
            length += 2 + file.length + 4 + 4;
            if (p.type() != Type.DELETE) {
                length += 4 + p.bytes().length;
            }
        }

        if (length > MAX_LENGTH) {
            throw new IllegalArgumentException("record too long: " + length + " bytes");
        }
        ByteBuffer b = ByteBuffer.allocate(HEADER + length);
        b.putInt(length);
        b.putInt(0); // CRC, filled in below
        b.put((byte) r.type().code);
        b.putLong(r.statementId());
        if (r instanceof PageChange p) {
            b.putShort((short) file.length);
            b.put(file);
            b.putInt(p.block());
            b.putInt(p.slot());
            if (p.type() != Type.DELETE) {
                b.putInt(p.bytes().length);
                b.put(p.bytes());
            }
        }
        byte[] out = b.array();
        b.putInt(4, crc(out, 0, length));
        return out;
    }

    /**
     * Decodes the record starting at {@code offset}. Returns null when there is no whole, intact
     * record there (too few bytes, a length past the end, a zero-filled tail, a CRC mismatch): that
     * is the end of the log, never an error. Throws when the CRC is valid but the contents are not a
     * v1 record: we wrote those bytes, so they are a newer format or a bug, and guessing would replay
     * the wrong change.
     */
    public static Decoded decode(byte[] log, int offset) {
        return decode(log, offset, UnaryOperator.identity());
    }

    /** {@link #decode} with each file name passed through {@code names}, so a reader can keep one String per file. */
    static Decoded decode(byte[] log, int offset, UnaryOperator<String> names) {
        int available = log.length - offset;
        if (available < HEADER) {
            return null;
        }
        ByteBuffer b = ByteBuffer.wrap(log);
        int length = b.getInt(offset);
        if (length < MIN_LENGTH || length > MAX_LENGTH || length > available - HEADER) {
            return null;
        }
        if (b.getInt(offset + 4) != crc(log, offset, length)) {
            return null;
        }

        b.position(offset + HEADER);
        int code = b.get() & 0xFF;
        Type type = Type.ofCode(code);
        if (type == null) {
            throw new IllegalStateException("unknown WAL record type " + code + " at offset " + offset);
        }
        long statementId = b.getLong();
        try {
            WalRecord record;
            if (type == Type.COMMIT) {
                record = new Commit(statementId);
            } else {
                byte[] file = new byte[b.getShort() & 0xFFFF];
                b.get(file);
                int block = b.getInt();
                int slot = b.getInt();
                byte[] bytes = null;
                if (type != Type.DELETE) {
                    bytes = new byte[b.getInt()];
                    b.get(bytes);
                }
                record = new PageChange(type, statementId, names.apply(new String(file, StandardCharsets.UTF_8)),
                        block, slot, bytes);
            }
            if (b.position() != offset + HEADER + length) {
                throw new IllegalStateException("WAL record at offset " + offset + " has " +
                        (offset + HEADER + length - b.position()) + " unexpected trailing bytes");
            }
            return new Decoded(record, HEADER + length);
        } catch (RuntimeException e) {
            if (e instanceof IllegalStateException) {
                throw e;
            }
            throw new IllegalStateException("malformed WAL record with a valid CRC at offset " + offset, e);
        }
    }

    /** CRC32C over the 4 length bytes and the {@code length} bytes after the CRC field. */
    private static int crc(byte[] log, int offset, int length) {
        CRC32C crc = new CRC32C();
        crc.update(log, offset, 4);
        crc.update(log, offset + HEADER, length);
        return (int) crc.getValue();
    }
}
