package lite.sqlite.server.storage.buffer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

import java.io.IOException;
import java.util.Set;
import java.util.TreeSet;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import lite.sqlite.server.storage.Block;
import lite.sqlite.server.storage.filemanager.FileManager;

/** LRU-2: a page used once leaves before a page used twice, and only a pin is a use. */
@DisplayName("BufferPool eviction")
class BufferPoolEvictionTest {

    private static Block block(int number) {
        return new Block("t.tbl", number);
    }

    private static void use(BufferPool pool, int number) throws IOException {
        pool.pinBlock(block(number));
        pool.unpinBlock(block(number));
    }

    private static Set<Integer> cached(BufferPool pool) {
        Set<Integer> blocks = new TreeSet<>();
        pool.forEachCached((block, dirty) -> blocks.add(block.getBlockNum()));
        return blocks;
    }

    @Test
    @DisplayName("two frames, pages 0 0 1 2: page 1 leaves, with 1 hit and 3 misses")
    void usedOnceLeavesFirst() throws IOException {
        BufferPool pool = new BufferPool(2, mock(FileManager.class));
        for (int number : new int[] {0, 0, 1, 2}) {
            use(pool, number);
        }
        assertEquals(Set.of(0, 2), cached(pool));
        assertEquals(1, pool.getHits());
        assertEquals(3, pool.getMisses());
    }

    @Test
    @DisplayName("a long scan does not push out a page used twice")
    void scanResistance() throws IOException {
        BufferPool pool = new BufferPool(3, mock(FileManager.class));
        use(pool, 0);
        use(pool, 0);
        for (int number = 1; number <= 20; number++) {
            use(pool, number);
            assertTrue(cached(pool).contains(0), "page 0 left when page " + number + " came in");
        }
    }

    @Test
    @DisplayName("changing, owning, flushing and unpinning a page are not uses")
    void bookkeepingIsNotAUse() throws IOException {
        BufferPool pool = new BufferPool(2, mock(FileManager.class));
        use(pool, 0);
        use(pool, 0);
        pool.pinBlock(block(1));
        pool.own(block(1), 7);
        pool.markDirtyBlock(block(1));
        pool.releaseOwnership(7);
        pool.flushBlock(block(1));
        pool.unpinBlock(block(1));

        use(pool, 2);

        assertEquals(Set.of(0, 2), cached(pool));
        assertEquals(1, pool.getHits());
    }
}
