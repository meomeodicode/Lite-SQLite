package lite.sqlite.server.storage;

import java.nio.ByteBuffer;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;

public class Page {
    public static final int PAGE_SIZE = 4096;
    public static final Charset CHARSET = StandardCharsets.US_ASCII;
    
    private final ByteBuffer buffer;
    
    public Page() {
        buffer = ByteBuffer.allocateDirect(PAGE_SIZE);
    }
    
    public Page(int blocksize) {
        buffer = ByteBuffer.allocateDirect(blocksize);
    }
    
    public Page(byte[] b) {
        buffer = ByteBuffer.wrap(b);
    }
    
    public int getInt(int offset) {
        return buffer.getInt(offset);
    }
    
    public void setInt(int offset, int n) {
        buffer.putInt(offset, n);
    }
    
    public long getLong(int offset) {
        return buffer.getLong(offset);
    }

    public void setLong(int offset, long n) {
        buffer.putLong(offset, n);
    }

    public byte[] getBytes(int offset) {
        buffer.position(offset);
        int length = buffer.getInt();
        byte[] b = new byte[length];
        buffer.get(b);
        return b;
    }
    
    public void setBytes(int offset, byte[] b) {
        buffer.position(offset);
        buffer.putInt(b.length);
        buffer.put(b);
    }
    
    public String getString(int offset) {
        byte[] b = getBytes(offset);
        return new String(b, CHARSET);
    }
    
    public void setString(int offset, String s) {
        byte[] b = s.getBytes(CHARSET);
        setBytes(offset, b);
    }
    
    public void write(int offset, byte[] data) {
        if (offset < 0 || offset + data.length > buffer.capacity()) {
            throw new IllegalArgumentException(
                String.format("Data exceeds page boundary: offset=%d, dataLength=%d, pageSize=%d", 
                             offset, data.length, buffer.capacity()));
        }
        buffer.position(offset);
        buffer.put(data);
    }
    
    public void read(int offset, byte[] data) {
        if (offset < 0 || offset + data.length > buffer.capacity()) {
            throw new IllegalArgumentException(
                String.format("Read exceeds page boundary: offset=%d, dataLength=%d, pageSize=%d", 
                             offset, data.length, buffer.capacity()));
        }
        buffer.position(offset);
        buffer.get(data);
    }
    
    public static int maxLength(int strlen) {
        float bytesPerChar = CHARSET.newEncoder().maxBytesPerChar();
        return Integer.BYTES + (strlen * (int)bytesPerChar);
    }
    
    /**
     * Byte offset of the page's LSN in the common header; bytes 8-15 (D-018). The LSN of the last
     * logged change to this page; 0 means no logged change yet. The buffer pool forces the log up to
     * this value before it writes the page (WAL rule).
     */
    public static final int PAGE_LSN_OFFSET = 8;

    /** Byte offset of the page's CRC32C in the common header (spec 6.1); bytes 16-19. */
    public static final int CHECKSUM_OFFSET = 16;

    /**
     * Writes this page's CRC32C at {@link #CHECKSUM_OFFSET}. Called on every write to disk.
     * After this, {@link #verifyChecksum()} returns true until any byte changes.
     */
    public void stampChecksum() {
        buffer.putInt(CHECKSUM_OFFSET, computeChecksum());
    }

    /** CRC32C over the whole page, with the 4 checksum bytes counted as zero (a checksum cannot cover itself). */
    private int computeChecksum() {
        java.util.zip.CRC32C crc = new java.util.zip.CRC32C();
        ByteBuffer view = buffer.duplicate(); // own position/limit; the page's buffer is untouched
        view.clear().limit(CHECKSUM_OFFSET);
        crc.update(view);
        crc.update(new byte[Integer.BYTES]);
        view.clear().position(CHECKSUM_OFFSET + Integer.BYTES);
        crc.update(view);
        return (int) crc.getValue();
    }

    /**
     * True when the stored CRC32C matches the page's bytes, or when every byte is zero (a page
     * appended but never written counts as new, Q1 answer b). Called on every read from disk.
     */
    public boolean verifyChecksum() {
        boolean allZero = true;
        for (int i = 0; i < buffer.capacity(); i++) {
            if (buffer.get(i) != 0) {
                allZero = false;
                break;
            }
        }
        // A page appended but never written is new, not corrupt (Postgres uses the same rule).
        return allZero || buffer.getInt(CHECKSUM_OFFSET) == computeChecksum();
    }

    public int capacity() {
        return buffer.capacity();
    }
    
    public ByteBuffer contents() {
        buffer.position(0);
        return buffer;
    }
    
    @Override
    public String toString() {
        return String.format("Page{capacity=%d, position=%d}", 
                           buffer.capacity(), buffer.position());
    }
}