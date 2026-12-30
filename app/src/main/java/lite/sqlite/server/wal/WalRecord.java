package lite.sqlite.server.wal;

import java.util.Arrays;
import java.util.Objects;

/**
 * One record of {@code wal.log} (contracts/wal-log-format.md). Its LSN is not a field: it is the
 * byte offset just past the record (D-018), so the reader attaches it ({@link WalEntry}).
 */
public sealed interface WalRecord permits WalRecord.PageChange, WalRecord.Commit {

    /** On-disk type codes; never renumber, a log written with one code must decode the same. */
    enum Type {
        INSERT(1), UPDATE(2), DELETE(3), COMMIT(4);

        final int code;

        Type(int code) {
            this.code = code;
        }

        static Type ofCode(int code) {
            for (Type t : values()) {
                if (t.code == code) {
                    return t;
                }
            }
            return null;
        }
    }

    long statementId();

    Type type();

    /**
     * A physiological change (D-019): what happened at one slot of one page. INSERT and UPDATE carry
     * the serialized row; DELETE carries no bytes.
     */
    record PageChange(Type type, long statementId, String file, int block, int slot, byte[] bytes)
            implements WalRecord {

        /** Shared by every DELETE: a log read into memory can hold millions of them (B27). */
        private static final byte[] NO_BYTES = new byte[0];

        public PageChange {
            Objects.requireNonNull(type, "type");
            if (type == Type.COMMIT) {
                throw new IllegalArgumentException("COMMIT is not a page change");
            }
            if (file == null || file.isEmpty()) {
                throw new IllegalArgumentException("file must not be empty");
            }
            if (block < 0 || slot < 0) {
                throw new IllegalArgumentException("block and slot must be >= 0: " + block + ", " + slot);
            }
            if (type == Type.DELETE) {
                if (bytes != null && bytes.length != 0) {
                    throw new IllegalArgumentException("DELETE carries no bytes");
                }
                bytes = NO_BYTES;
            } else if (bytes == null) {
                throw new IllegalArgumentException(type + " needs the row bytes");
            }
        }

        public static PageChange insert(long statementId, String file, int block, int slot, byte[] bytes) {
            return new PageChange(Type.INSERT, statementId, file, block, slot, bytes);
        }

        public static PageChange update(long statementId, String file, int block, int slot, byte[] bytes) {
            return new PageChange(Type.UPDATE, statementId, file, block, slot, bytes);
        }

        public static PageChange delete(long statementId, String file, int block, int slot) {
            return new PageChange(Type.DELETE, statementId, file, block, slot, null);
        }

        // Arrays compare by reference in a record's generated equals; compare the row bytes instead.
        @Override
        public boolean equals(Object o) {
            return o instanceof PageChange p && type == p.type && statementId == p.statementId
                    && file.equals(p.file) && block == p.block && slot == p.slot
                    && Arrays.equals(bytes, p.bytes);
        }

        @Override
        public int hashCode() {
            return Objects.hash(type, statementId, file, block, slot, Arrays.hashCode(bytes));
        }

        @Override
        public String toString() {
            return type + "{stmt=" + statementId + ", " + file + "#" + block + "/" + slot
                    + ", bytes=" + bytes.length + "}";
        }
    }

    /** Marks a statement committed. Carries the statement id only (D-017). */
    record Commit(long statementId) implements WalRecord {
        @Override
        public Type type() {
            return Type.COMMIT;
        }
    }
}
