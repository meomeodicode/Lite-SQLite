package lite.sqlite.server.storage.buffer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

import java.io.IOException;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import lite.sqlite.server.storage.Block;
import lite.sqlite.server.storage.CorruptPageException;
import lite.sqlite.server.storage.filemanager.FileManager;

/** A page that cannot be read must cost the pool nothing: no frame, and no cached page. */
@DisplayName("BufferPool after a failed read")
class BufferPoolReadFailureTest {

    private static final Block BAD = new Block("t.tbl", 9);

    private FileManager files;

    @BeforeEach
    void setUp() throws IOException {
        files = mock(FileManager.class);
        doThrow(new CorruptPageException(BAD)).when(files).read(eq(BAD), any());
    }

    @Test
    @DisplayName("more failed reads than frames: every frame is still usable")
    void failedReadsDoNotUseUpFrames() throws IOException {
        BufferPool pool = new BufferPool(2, files);

        for (int attempt = 0; attempt < 5; attempt++) {
            assertThrows(CorruptPageException.class, () -> pool.pinBlock(BAD));
        }

        assertEquals(2, pool.getFreeFrames());
        assertNotNull(pool.pinBlock(new Block("t.tbl", 0)));
        assertNotNull(pool.pinBlock(new Block("t.tbl", 1)));
    }

    @Test
    @DisplayName("full pool: a failed read evicts and writes nothing")
    void failedReadDoesNotEvict() throws IOException {
        BufferPool pool = new BufferPool(1, files);
        Block cached = new Block("t.tbl", 0);
        pool.pinBlock(cached);
        pool.markDirtyBlock(cached);
        pool.unpinBlock(cached);

        assertThrows(CorruptPageException.class, () -> pool.pinBlock(BAD));
        pool.pinBlock(cached);

        verify(files, never()).write(any(), any());
        verify(files, times(1)).read(eq(cached), any()); // still cached, not read again
    }
}
