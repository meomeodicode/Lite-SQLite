package lite.sqlite.server.storage.record;

import lite.sqlite.server.storage.Block;
import lite.sqlite.server.storage.Page;
import lite.sqlite.server.storage.buffer.BufferPool;
import lite.sqlite.server.storage.table.RecordId;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

public class SlottedRecordPage {
    private static final int HEADER_SIZE = 32;   
    private static final int SLOT_SIZE = 8;       
    
    private static final int SLOT_OFFSET = 0;     
    private static final int SLOT_LENGTH = 4;     
    
    private static final int DIRECTORY_OFFSET = 0;  
    
    private static final int RECORD_COUNT_OFFSET = 0;  
    private static final int FREE_POINTER_OFFSET = 4;
    
    private final Page page;
    private final Schema schema;
    private final Block blockId;
    private final BufferPool bufferPool;
    private final PageLog log;

    /**
     * Creates a record page view without a log: changes only mark the block dirty. For reads and for
     * unit tests; the engine's write paths use the constructor that takes a {@link PageLog}.
     *
     * @param page backing page bytes
     * @param schema schema used for record serialization
     * @param blockId physical block identifier
     * @param bufferPool buffer pool used for dirty tracking
     */
    public SlottedRecordPage(Page page, Schema schema, Block blockId, BufferPool bufferPool) {
        this(page, schema, blockId, bufferPool, null);
    }

    /**
     * Creates a record page view whose every change is logged through {@code log} before it
     * counts: each successful insert, update or delete appends one record and stamps the page with
     * that record's LSN (D-019). Before the change, the log's statement takes ownership of the block.
     *
     * @param log the running statement's log, or null for no logging
     */
    public SlottedRecordPage(Page page, Schema schema, Block blockId, BufferPool bufferPool, PageLog log) {
        this.page = page;
        this.schema = schema;
        this.blockId = blockId;
        this.bufferPool = bufferPool;
        this.log = log;
    }
    
    /**
     * Inserts one logical record into the page.
     *
     * @param record logical record values
     * @return true when insertion succeeds, false when insufficient space
     */
    public boolean insert(Object[] record) {
        return insertBytes(serializeRecord(record));
    }

    private boolean insertBytes(byte[] row) {
        if (row.length > largestRowThatFits()) {
            return false;
        }
        beforeChange();
        if (!hasSpace(row.length + SLOT_SIZE)) {
            compactPage();
        }
        int slot = getRecordCount(); // after compaction, which restarts the slots when no row is left
        int recordOffset = getFreeSpacePointer() - row.length;
        page.write(recordOffset, row);
        setRecordCount(slot + 1);
        setFreeSpacePointer(recordOffset);
        setSlot(slot, recordOffset, row.length);
        recordChange(PageLog.Op.INSERT, slot, row);
        return true;
    }

    /**
     * Whether {@link #insert} of this row would succeed. Changes nothing: a page may change only
     * together with a logged change, or replay could not reproduce it (research R-5).
     */
    public boolean canFit(Object[] record) {
        return serializeRecord(record).length <= largestRowThatFits();
    }

    /**
     * Size in bytes of the largest row an insert would accept, counting the space a compaction would
     * free when the insert is allowed to compact. Negative when not even a slot fits. Changes nothing.
     */
    public int largestRowThatFits() {
        int space = getFragmentationRatio() > 0.2 ? spaceAfterCompaction() : contiguousSpace();
        return space - SLOT_SIZE;
    }

    /**
     * Applies one logged change again, from its raw row bytes, through the same code as normal running
     * (recovery, FR-005), and stamps the page with {@code lsn}. Logs nothing. Throws when the change
     * cannot land in its logged slot, and changes nothing: the page is not in the state the log says it was.
     */
    public void redo(PageLog.Op op, int slot, byte[] row, long lsn) {
        if (log != null) {
            throw new IllegalStateException("redo on a page view that logs its changes");
        }
        boolean applied = switch (op) {
            case INSERT -> slot == slotForInsert(row.length) && insertBytes(row);
            case UPDATE -> updateBytes(slot, row);
            case DELETE -> delete(slot);
        };
        if (!applied) {
            throw new IllegalStateException("cannot replay " + op + " at " + blockId + " slot " + slot
                    + " (LSN " + lsn + "): the page does not match the log");
        }
        page.setLong(Page.PAGE_LSN_OFFSET, lsn);
    }

    /** The slot an insert of this size would use: compacting a page with no live row restarts its slots. */
    private int slotForInsert(int length) {
        boolean restarts = !hasSpace(length + SLOT_SIZE) && !hasLiveRow();
        return restarts ? 0 : getRecordCount();
    }

    private boolean hasLiveRow() {
        for (int slot = 0; slot < getRecordCount(); slot++) {
            if (isLive(slot)) {
                return true;
            }
        }
        return false;
    }

    private boolean isLive(int slot) {
        return slot >= 0 && slot < getRecordCount()
                && page.getInt(HEADER_SIZE + slot * SLOT_SIZE + SLOT_OFFSET) != -1;
    }

    private void setSlot(int slot, int recordOffset, int length) {
        int slotOffset = HEADER_SIZE + slot * SLOT_SIZE;
        page.setInt(slotOffset + SLOT_OFFSET, recordOffset);
        page.setInt(slotOffset + SLOT_LENGTH, length);
    }

    private int contiguousSpace() {
        return getFreeSpacePointer() - HEADER_SIZE - getRecordCount() * SLOT_SIZE;
    }

    /** What {@link #contiguousSpace} would be after {@link #compactPage}, without compacting. */
    private int spaceAfterCompaction() {
        int liveBytes = 0;
        for (int slot = 0; slot < getRecordCount(); slot++) {
            if (isLive(slot)) {
                liveBytes += page.getInt(HEADER_SIZE + slot * SLOT_SIZE + SLOT_LENGTH);
            }
        }
        int slots = hasLiveRow() ? getRecordCount() : 0; // compaction restarts the slots of an empty page
        return Page.PAGE_SIZE - HEADER_SIZE - slots * SLOT_SIZE - liveBytes;
    }

    /**
     * Computes the proportion of deleted slots within the current slot directory.
     *
     * @return fragmentation ratio in the range [0, 1]
     */
    private double getFragmentationRatio() {
        int total = getRecordCount();
        if (total == 0) return 0.0;
        
        int active = 0;
        for (int slot = 0; slot < total; slot++) {
            int slotOffset = DIRECTORY_OFFSET + HEADER_SIZE + (slot * SLOT_SIZE);
            if (page.getInt(slotOffset + SLOT_OFFSET) != -1) {
                active++;
            }
        }
        return 1.0 - ((double) active / total);
    }
        
    /**
     * Updates the record at a given slot, relocating it when needed.
     *
     * @param slot slot number
     * @param record new record values
     * @return true when update succeeds, false otherwise
     */
    public boolean update(int slot, Object[] record) {
        return isLive(slot) && updateBytes(slot, serializeRecord(record));
    }

    private boolean updateBytes(int slot, byte[] row) {
        if (!isLive(slot)) {
            return false;
        }
        int slotOffset = HEADER_SIZE + slot * SLOT_SIZE;
        int recordOffset = page.getInt(slotOffset + SLOT_OFFSET);
        boolean moves = row.length > page.getInt(slotOffset + SLOT_LENGTH); // too big for its place
        boolean compacts = moves && !hasSpace(row.length);
        // Decide before changing anything, so a failure changes nothing.
        if (compacts && (getFragmentationRatio() < 0.2 || row.length > spaceAfterCompaction())) {
            return false;
        }
        beforeChange();
        if (compacts) {
            compactPage();
        }
        if (moves) {
            recordOffset = getFreeSpacePointer() - row.length;
            setFreeSpacePointer(recordOffset);
        }
        page.write(recordOffset, row);
        setSlot(slot, recordOffset, row.length);
        recordChange(PageLog.Op.UPDATE, slot, row);
        return true;
    }

    /**
     * Marks a slot as deleted and optionally compacts the page.
     *
     * @param slot slot number to delete
     * @return true when delete succeeds, false for an invalid or already deleted slot
     */
    public boolean delete(int slot) {
        if (!isLive(slot)) {
            return false; // also when already deleted: a change that changes nothing must not be logged
        }
        beforeChange();

        int slotOffset = DIRECTORY_OFFSET + HEADER_SIZE + (slot * SLOT_SIZE);
        page.setInt(slotOffset + SLOT_OFFSET, -1);
        page.setInt(slotOffset + SLOT_LENGTH, 0);

        if (shouldCompact()) {
            compactPage();
        }
        recordChange(PageLog.Op.DELETE, slot, null);
        return true;
    }
    
    /**
     * Reads and deserializes a record by slot number.
     *
     * @param slot slot number
     * @return record values or null when slot is empty/invalid
     */
    public Object[] getRecord(int slot) {
        if (slot < 0 || slot >= getRecordCount()) {
            return null;
        }
        
        int slotOffset = DIRECTORY_OFFSET + HEADER_SIZE + (slot * SLOT_SIZE);
        int recordOffset = page.getInt(slotOffset + SLOT_OFFSET);
        int recordLength = page.getInt(slotOffset + SLOT_LENGTH);
        
        if (recordOffset == -1) {
            return null;
        }
        
        byte[] recordData = new byte[recordLength];
        page.read(recordOffset, recordData);
        
        return deserializeRecord(recordData);
    }
    
    /**
     * Returns all non-deleted records together with their slot metadata.
     *
     * @return list of record-with-slot wrappers
     */
    public List<RecordWithSlot> getAllRecords() {
        List<RecordWithSlot> result = new ArrayList<>();
        int recordCount = getRecordCount();
        
        for (int slot = 0; slot < recordCount; slot++) {
            int slotOffset = DIRECTORY_OFFSET + HEADER_SIZE + (slot * SLOT_SIZE);
            int recordOffset = page.getInt(slotOffset + SLOT_OFFSET);
            
            if (recordOffset != -1) {
                Object[] record = getRecord(slot);
                if (record != null) {
                    result.add(new RecordWithSlot(record, slot, blockId));
                }
            }
        }
        
        return result;
    }
    
    /**
     * Checks whether the page currently has sufficient contiguous free space.
     *
     * @param size required bytes
     * @return true when enough space is available
     */
    public boolean hasSpace(int size) {
        return size <= contiguousSpace();
    }
    
    /**
     * Returns the number of slots tracked in the directory.
     *
     * @return record count
     */
    public int getRecordCount() {
        return page.getInt(RECORD_COUNT_OFFSET);
    }
    
    /**
     * Persists record count in page header.
     *
     * @param count new slot count
     */
    private void setRecordCount(int count) {
        page.setInt(RECORD_COUNT_OFFSET, count);
    }
 
    /**
     * Reads free-space pointer from page header.
     *
     * @return free-space pointer offset
     */
    private int getFreeSpacePointer() {
        // A page that never held a row is all zeros; nothing writes the pointer before the first insert.
        return getRecordCount() == 0 ? Page.PAGE_SIZE : page.getInt(FREE_POINTER_OFFSET);
    }
    
    /**
     * Writes free-space pointer in page header.
     *
     * @param pointer new pointer value
     */
    private void setFreeSpacePointer(int pointer) {
        if (pointer < DIRECTORY_OFFSET + HEADER_SIZE || pointer > Page.PAGE_SIZE) {
            throw new IllegalArgumentException("Invalid free space pointer: " + pointer);
        }
        page.setInt(FREE_POINTER_OFFSET, pointer);
    }
    
    /** Starts a change that will succeed. Every path that changes a byte of the page goes through here first. */
    private void beforeChange() {
        if (log != null) {
            log.beforeChange(blockId);
        }
    }

    /**
     * Ends a successful change. With a log: append the change record and stamp the page with its LSN, so the pool can keep the
     * WAL rule. Without one: only mark the block dirty.
     */
    private void recordChange(PageLog.Op op, int slot, byte[] rowBytes) {
        if (log == null) {
            markDirty();
            return;
        }
        try {
            long lsn = log.logChange(blockId, op, slot, rowBytes);
            page.setLong(Page.PAGE_LSN_OFFSET, lsn);
        } catch (IOException e) {
            throw new UncheckedIOException("Cannot log " + op + " at " + blockId + " slot " + slot + ": " + e.getMessage(), e);
        }
    }

    /**
     * Marks the owning block as dirty in the buffer pool.
     */
    private void markDirty() {
        if (bufferPool != null && blockId != null) {
            bufferPool.markDirtyBlock(blockId);
        }
    }
    
    /**
     * Serializes logical record values to binary form based on schema.
     *
     * @param record logical record values
     * @return encoded bytes
     */
    private byte[] serializeRecord(Object[] record) {
        int estimatedSize = rowSize(schema, record);
        ByteBuffer buffer = ByteBuffer.allocate(estimatedSize);
        
        for (int i = 0; i < schema.getColumnCount(); i++) {
            Column column = schema.getColumn(i);
            Object value = i < record.length ? record[i] : null;
            
            switch (column.getType()) {
                case INTEGER:
                    buffer.putInt(value != null ? (Integer)value : 0);
                    break;
                    
                case VARCHAR:
                    String strValue = value != null ? value.toString() : "";
                    byte[] stringBytes = strValue.getBytes(StandardCharsets.UTF_8);
                    int length = Math.min(stringBytes.length, 255);
                    
                    buffer.put((byte)length);
                    buffer.put(stringBytes, 0, length);
                    break;
                    
            }
        }
        
        byte[] result = new byte[buffer.position()];
        buffer.rewind();
        buffer.get(result);

        return result;
    }

    /**
     * Deserializes binary record bytes into schema-aligned values.
     *
     * @param data encoded record bytes
     * @return decoded logical record values
     */
    private Object[] deserializeRecord(byte[] data) {

        ByteBuffer buffer = ByteBuffer.wrap(data);
        Object[] record = new Object[schema.getColumnCount()];
        
        for (int i = 0; i < schema.getColumnCount(); i++) {
            Column column = schema.getColumn(i);
            
            switch (column.getType()) {
                case INTEGER:
                    record[i] = buffer.getInt();
                    break;
                    
                case VARCHAR:
                    int length = buffer.get() & 0xFF; 
                    
                    byte[] stringBytes = new byte[length];
                    buffer.get(stringBytes, 0, length);
                    record[i] = new String(stringBytes, StandardCharsets.UTF_8);
                    break;
            }
        }
        
        return record;
    }
    
    /**
     * Size in bytes of the row as stored on a page. Throws when no page could hold it.
     *
     * @param record logical record values
     */
    public static int rowSize(Schema schema, Object[] record) {
        int size = encodedSize(schema, record);
        int maxRecordSize = Page.PAGE_SIZE - HEADER_SIZE - SLOT_SIZE - 100; // Leave some margin
        if (size > maxRecordSize) {
            throw new IllegalArgumentException("Record too large: " + size + " bytes (max: " + maxRecordSize + ")");
        }
        return size;
    }

    private static int encodedSize(Schema schema, Object[] record) {
        int size = 0;
        
        for (int i = 0; i < schema.getColumnCount(); i++) {
            Column column = schema.getColumn(i);
            
            switch (column.getType()) {
                case INTEGER:
                    size += 4; // 4 bytes for int
                    break;
                    
                case VARCHAR:
                    // 1 byte for length + string bytes
                    String strValue = i < record.length && record[i] != null ? 
                                    record[i].toString() : "";
                    size += 1 + Math.min(strValue.getBytes(StandardCharsets.UTF_8).length, 255);
                    break;
            }
        }
        
        return size;
    }

    /**
     * Compacts live records to reclaim fragmented free space. Call only inside a change that then
     * succeeds: that change's record is the only trace of the compaction in the log (R-5).
     */
    private void compactPage() {
        int recordCount = getRecordCount();
        if (recordCount == 0) return;

        List<byte[]> activeRecord = new ArrayList<>();
        List<Integer> activeSlots = new ArrayList<>();

        for (int slot = 0; slot < recordCount; slot++) {
            int slotOffset = DIRECTORY_OFFSET + HEADER_SIZE + (slot * SLOT_SIZE);
            int recordOffset = page.getInt(slotOffset + SLOT_OFFSET);
            int recordLength = page.getInt(slotOffset + SLOT_LENGTH);
            
            if (recordOffset != -1) {
                byte[] recordData = new byte[recordLength];
                page.read(recordOffset, recordData);
                activeRecord.add(recordData);
                activeSlots.add(slot);
            }
        }

        if (activeRecord.isEmpty()) {
            setRecordCount(0);
            setFreeSpacePointer(Page.PAGE_SIZE);
            return;
        } 

        for (int slot = 0; slot < recordCount; slot++) {
            int slotOffset = DIRECTORY_OFFSET + HEADER_SIZE + (slot * SLOT_SIZE);
            page.setInt(slotOffset + SLOT_OFFSET, -1);
            page.setInt(slotOffset + SLOT_LENGTH, 0);
        }
    
        int newFreePointer = Page.PAGE_SIZE;
    
        for (int i = 0; i < activeRecord.size(); i++) {
            byte[] recordData = activeRecord.get(i);
            int originalSlot = activeSlots.get(i);
        
            newFreePointer -= recordData.length;
            page.write(newFreePointer, recordData);
            
            int slotOffset = DIRECTORY_OFFSET + HEADER_SIZE + (originalSlot * SLOT_SIZE);
            page.setInt(slotOffset + SLOT_OFFSET, newFreePointer);
            page.setInt(slotOffset + SLOT_LENGTH, recordData.length);
        }
    
        setFreeSpacePointer(newFreePointer);
    }

    /**
     * Determines whether deletion fragmentation has crossed the compaction threshold.
     *
     * @return true when compaction is recommended
     */
    private boolean shouldCompact() {
        int total = getRecordCount();
        if (total <= 2) return false;
        
        int deleted = 0;
        for (int slot = 0; slot < total; slot++) {
            int slotOffset = DIRECTORY_OFFSET + HEADER_SIZE + (slot * SLOT_SIZE);
            if (page.getInt(slotOffset + SLOT_OFFSET) == -1) {
                deleted++;
            }
        }
        
        return (double) deleted / total > 0.3; 
    }
    
    public static class RecordWithSlot {
        private Object[] record;
        private int slot;
        private Block block;  // Add this!
        
        /**
         * Creates a tuple of record data with physical location metadata.
         *
         * @param record logical values
         * @param slot slot number
         * @param block owning block
         */
        public RecordWithSlot(Object[] record, int slot, Block block) {
            this.record = record;
            this.slot = slot;
            this.block = block;
        }
        
        /**
         * Returns record values.
         *
         * @return logical values
         */
        public Object[] getRecord() {
            return record;
        }
        
        /**
         * Returns slot number.
         *
         * @return slot number
         */
        public int getSlot() {
            return slot;
        }
        
        /**
         * Returns owning block.
         *
         * @return block id
         */
        public Block getBlock() {
            return block;
        }
        
        /**
         * Converts this wrapper to a stable record identifier.
         *
         * @return record id
         */
        public RecordId toRecordId() {
            return new RecordId(block, slot);
        }

    }

    /**
     * Prints a coarse visualization of page layout and occupancy statistics.
     */
    public void visualizePage() {
    int pageSize = Page.PAGE_SIZE;
    int directorySpace = HEADER_SIZE + (getRecordCount() * SLOT_SIZE);
    int usedDataSpace = pageSize - getFreeSpacePointer();
    int freeSpace = getFreeSpacePointer() - directorySpace;
    
    System.out.println("=== PAGE LAYOUT ===");
    System.out.println("Total size: " + pageSize + " bytes");
    System.out.println("Records: " + getRecordCount());
    
    // Visual representation
    StringBuilder visual = new StringBuilder("[");
    
    // Header
    for (int i = 0; i < HEADER_SIZE; i += 100) {
        visual.append("H");
    }
    
    // Directory
    for (int i = HEADER_SIZE; i < directorySpace; i += 100) {
        visual.append("D");
    }
    
    // Free space
    for (int i = 0; i < freeSpace; i += 100) {
        visual.append(".");
    }
    
    // Used data
    for (int i = 0; i < usedDataSpace; i += 100) {
        visual.append("X");
    }
    
    visual.append("]");
    System.out.println(visual.toString());
    System.out.println("H: Header | D: Directory | .: Free | X: Data");
    
    // Print statistics
    System.out.println("Directory space: " + directorySpace + " bytes (" + 
                      (directorySpace * 100 / pageSize) + "%)");
    System.out.println("Free space: " + freeSpace + " bytes (" + 
                      (freeSpace * 100 / pageSize) + "%)");
    System.out.println("Used data space: " + usedDataSpace + " bytes (" + 
                      (usedDataSpace * 100 / pageSize) + "%)");
    
    // Fragmentation info
    System.out.println("Fragmentation: " + (getFragmentationRatio() * 100) + "%");
}
}
