package lite.sqlite.server.storage;

/**
 * A page read from disk failed its CRC32C check (T0.3). Never swallowed or retried: the bytes on
 * disk are not what the engine wrote, so any answer built from them would be silent wrong data.
 * Unchecked so it reaches the statement's caller unwrapped.
 */
public class CorruptPageException extends RuntimeException {

    public CorruptPageException(Block block) {
        super("corrupt page: checksum mismatch in " + block.getFileName() + " block " + block.getBlockNum());
    }
}
