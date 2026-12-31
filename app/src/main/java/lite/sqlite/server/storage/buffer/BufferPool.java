package lite.sqlite.server.storage.buffer;

import java.io.IOException;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.concurrent.locks.ReentrantReadWriteLock;


import lite.sqlite.server.storage.Block;
import lite.sqlite.server.storage.Frame;
import lite.sqlite.server.storage.LRUCache;
import lite.sqlite.server.storage.Page;
import lite.sqlite.server.storage.filemanager.FileManager;

public class BufferPool {

    private final int poolCapacity;
    private final FileManager fManager;
    private final LRUCache<Block, Frame> cache;
    private final Deque<Frame> freeFrames;
    private final ReentrantReadWriteLock lock;
    private final LogForcer wal;
    /** Told about every pinned block, for display; null (the default) when nobody watches. */
    private Consumer<Block> pinListener;

    /** A pool without a log: the WAL rule is a no-op. For tools and unit tests. */
    public BufferPool(int poolCapacity, FileManager fManager) {
        this(poolCapacity, fManager, LogForcer.NONE);
    }

    /** A pool that forces {@code wal} up to a page's pageLSN before writing the page (WAL rule). */
    public BufferPool(int poolCapacity, FileManager fManager, LogForcer wal) {
        this.poolCapacity = poolCapacity;
        this.fManager = fManager;
        this.wal = wal;
        this.cache = new LRUCache<>(poolCapacity, 2); 
        this.freeFrames = new ArrayDeque<>(poolCapacity);
        this.lock = new ReentrantReadWriteLock();
        
        for (int i = 0; i < poolCapacity; i++) {
            freeFrames.push(new Frame());
        }
    }

    /** Counts as one use of the page for LRU-2; unpinning, changing or flushing it does not. */
    public Page pinBlock(Block block) throws IOException {
        lock.writeLock().lock();
        try {
            Frame frame = cache.get(block);
            if (pinListener != null) {
                pinListener.accept(block);
            }
            
            if (frame != null) {
                frame.pin();
                return frame.getPage();
            }
            
            // Read before taking a frame: if the read throws, the pool has lost no frame and
            // evicted no page.
            Page page = new Page();
            fManager.read(block, page);
            frame = allocateFrame();
            frame.setBlockId(block);
            frame.setPage(page);
            frame.pin();
            cache.put(block, frame);
            
            return page;
            
        } finally {
            lock.writeLock().unlock();
        }
    }
    
    public void unpinBlock(Block blockId) {
        lock.writeLock().lock();
        try {
            Frame frame = cache.peek(blockId);
            if (frame != null) {
                frame.unpin();
            }
        } finally {
            lock.writeLock().unlock();
        }
    }
    
    public void flushBlock(Block blockId) throws IOException {
        lock.readLock().lock();
        try {
            Frame frame = cache.peek(blockId);
            if (frame != null && frame.isDirty() && !frame.isOwned()) {
                writePage(blockId, frame.getPage());
                frame.setDirty(false);
            }
        } finally {
            lock.readLock().unlock();
        }
    }

    /**
     * The only path from the pool to a data file. WAL rule (FR-008): the log is durable up to the
     * page's last change before the page is written, so a page on disk never shows a change the log
     * could lose. A page that no logged change touched has pageLSN 0, and the force is a no-op.
     */
    private void writePage(Block block, Page page) throws IOException {
        wal.forceUpTo(page.getLong(Page.PAGE_LSN_OFFSET));
        fManager.write(block, page);
    }
    
    public void flushAll() throws IOException {
        lock.writeLock().lock();
        try {
            cache.forEachValue(frame -> {
                // No-steal: a running statement's pages wait for its commit (or are restored by abort).
                if (frame.isDirty() && !frame.isOwned()) {
                    try {
                        writePage(frame.getBlockId(), frame.getPage());
                        frame.setDirty(false);
                    } catch (IOException e) {
                        throw new RuntimeException("Failed to flush frame", e);
                    }
                }
            });
            // Callers treat a returned flushAll as "this statement survives a power loss", but the
            // files are "rw" (T0.2), so the writes above only reached the OS page cache. Force once,
            // after every page is written (one fsync per file, not per page), and still under the
            // lock so no page can be dirtied and evicted between the writes and the sync.
            fManager.forceAll();
        }
        finally {
            lock.writeLock().unlock();
        }
    }
    
    public void markDirtyBlock(Block block) {
        lock.writeLock().lock();
        try {
            Frame frame = cache.peek(block);
            if (frame != null) {
                frame.setDirty(true);
            }
        }
        finally {
            lock.writeLock().unlock();
        }
    }

    /**
     * Makes {@code statementId} the owner of {@code block}, whose page it is about to change. Must come
     * before the first byte changes: the pool keeps a copy of the page as it is now, for
     * {@link #restore}. The frame stays owned until {@link #releaseOwnership} (commit) or
     * {@link #restore} (abort). The block must be cached, as it is while the statement has it pinned.
     */
    public void own(Block block, long statementId) {
        lock.writeLock().lock();
        try {
            Frame frame = cache.peek(block);
            if (frame == null) {
                throw new IllegalStateException("block " + block + " is not in the buffer pool");
            }
            if (frame.isOwned() && frame.getOwner() != statementId) {
                throw new IllegalStateException("block " + block + " is owned by statement " + frame.getOwner());
            }
            frame.own(statementId);
        } finally {
            lock.writeLock().unlock();
        }
    }

    /** Commit: the statement's frames keep their changes (still dirty) but are no longer owned. */
    public void releaseOwnership(long statementId) {
        lock.writeLock().lock();
        try {
            cache.forEachValue(frame -> {
                if (frame.getOwner() == statementId) {
                    frame.release();
                }
            });
        } finally {
            lock.writeLock().unlock();
        }
    }

    /**
     * Abort (D-024): puts every page the statement owns back to what it was before the statement's
     * first change, from memory. Reading the page from disk again would be wrong: the file may lack
     * committed changes that so far exist only in this frame and the log. Returns the number of pages
     * restored.
     */
    public int restore(long statementId) {
        lock.writeLock().lock();
        try {
            int[] restored = {0};
            cache.forEachValue(frame -> {
                if (frame.getOwner() == statementId) {
                    frame.restore();
                    restored[0]++;
                }
            });
            return restored[0];
        } finally {
            lock.writeLock().unlock();
        }
    }

    private Frame allocateFrame() throws IOException {
        
        if (!freeFrames.isEmpty()) {
            return freeFrames.pop();
        }
        
        // evict() skips pinned frames and frames a running statement owns (no-steal).
        Object[] victim = cache.evict();
        if (victim == null) {
            throw new StatementTooLargeException(poolCapacity);
        }
        Block victimBlock = (Block) victim[0];
        Frame victimFrame = (Frame) victim[1];
        if (victimFrame.isDirty()) {
            boolean written = false;
            try {
                writePage(victimBlock, victimFrame.getPage());
                written = true;
            } finally {
                // evict() already took it out of the cache: put it back, or its change is lost, on an Error too.
                if (!written) {
                    cache.put(victimBlock, victimFrame);
                }
            }
        }
        victimFrame.reset();
        return victimFrame;
    }
    
    /** {@code listener} runs under the pool's lock: it must be quick and must not call the pool. */
    public void setPinListener(Consumer<Block> listener) {
        lock.writeLock().lock();
        try {
            pinListener = listener;
        } finally {
            lock.writeLock().unlock();
        }
    }

    /** Visits each cached block and whether it is dirty. Does not count as an access, so eviction order is unchanged. */
    public void forEachCached(BiConsumer<Block, Boolean> action) {
        lock.readLock().lock();
        try {
            cache.forEachValue(frame -> action.accept(frame.getBlockId(), frame.isDirty()));
        } finally {
            lock.readLock().unlock();
        }
    }

    public double getHitRatio() {
        return cache.getHitRatio(); 
    }
    
    public int getHits() {
        return cache.getHits();
    }
    
    public int getMisses() {
        return cache.getMisses();
    }
    
    public int getPoolSize() {
        return poolCapacity;
    }
    
    public int getUsedFrames() {
        return cache.size();
    }
    
    public int getFreeFrames() {
        return freeFrames.size();
    }
    
    public void printStatistics() {
        System.out.println("Buffer Pool Statistics:");
        System.out.println("  Pool Capacity: " + poolCapacity);
        System.out.println("  Free Frames: " + getFreeFrames());
        cache.printCacheState();
    }
    
    public void close() throws IOException {
        lock.writeLock().lock();
        try {
            cache.clear();
            freeFrames.clear();
        } finally {
            lock.writeLock().unlock();
        }
    }
}