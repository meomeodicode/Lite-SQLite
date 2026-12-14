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
    /** The page and its dirty flag from before the owner's first change (D-024); null when not owned. */
    private byte[] savedPage;
    private boolean savedDirty;

    public long getOwner() {
        return owner;
    }

    /** Call before the statement's first change to the page: keeps a copy for {@link #restore}. Repeats do nothing. */
    public void own(long statementId) {
        if (owner == statementId) {
            return;
        }
        savedPage = new byte[page.capacity()];
        page.read(0, savedPage);
        savedDirty = dirty;
        owner = statementId;
        dirty = true;
    }

    /** The owner committed: its changes stay, the frame stays dirty, and the copy is no longer needed. */
    public void release() {
        owner = NO_OWNER;
        savedPage = null;
    }

    /** The owner aborted: back to the copy, in place, so the page's current users and pins stay valid. */
    public void restore() {
        page.write(0, savedPage);
        dirty = savedDirty;
        release();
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
        release();
        this.lastAccessTime = System.currentTimeMillis();
    }

    @Override
    public String toString() {
        return String.format("Frame{block=%s, pinCount=%d, dirty=%b, owner=%d}",
                           blockId, pinCount, dirty, owner);
    }
}