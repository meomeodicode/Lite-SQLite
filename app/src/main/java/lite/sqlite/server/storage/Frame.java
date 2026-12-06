package lite.sqlite.server.storage;

public class Frame {
    /** {@link #getOwner()} when no running statement has changed this frame. */
    public static final long NO_OWNER = -1;

    private Block blockId;
    private Page page;
    private int pinCount = 0;
    private boolean dirty;
    private long lastAccessTime;
    /** Statement whose uncommitted changes this frame holds (no-steal, D-020); NO_OWNER otherwise. */
    private long owner = NO_OWNER;

    public long getOwner() {
        return owner;
    }

    public void setOwner(long owner) {
        this.owner = owner;
    }

    public boolean isOwned() {
        return owner != NO_OWNER;
    }
    
    public Frame() {
        this.page = null;  
        this.pinCount = 0;
        this.dirty = false;
        this.blockId = null;
        this.lastAccessTime = System.currentTimeMillis();
    }
    
    public void pin() {
        pinCount++;
        lastAccessTime = System.currentTimeMillis();
    }
    
    public void unpin() {
        if (pinCount > 0) {
            pinCount--;
        }
    }
    
    public boolean isPinned() {
        return pinCount > 0;
    }
    
    public int getPinCount() {
        return pinCount;
    }
    
    public void setDirty(boolean dirty) {
        this.dirty = dirty;
    }
    
    public boolean isDirty() {
        return dirty;
    }
    
    public void assignToBlock(Block blockId) {
        this.blockId = blockId;
        if (this.page == null) {
            this.page = new Page();
        }
    }
    
    public Block getBlockId() {
        return blockId;
    }
    
    public void setBlockId(Block blockId) {
        this.blockId = blockId;
    }

    public Page getPage() {
        lastAccessTime = System.currentTimeMillis();
        return page;
    }

    public void setPage(Page page) {
        this.page = page;
    }
    
    public long getLastAccessTime() {
        return lastAccessTime;
    }
    

    /** Evictable: not pinned, and not holding a running statement's uncommitted changes (no-steal). */
    public boolean isReplaceable() {
        return pinCount == 0 && !isOwned();
    }
    
    public void reset() {
        this.blockId = null;
        this.page = null;
        this.pinCount = 0;
        this.dirty = false;
        this.owner = NO_OWNER;
        this.lastAccessTime = System.currentTimeMillis();
    }

    @Override
    public String toString() {
        return String.format("Frame{block=%s, pinCount=%d, dirty=%b, owner=%d}",
                           blockId, pinCount, dirty, owner);
    }
}