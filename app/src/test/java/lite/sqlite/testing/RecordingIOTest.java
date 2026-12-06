package lite.sqlite.testing;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Path;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import lite.sqlite.server.storage.io.FileIO;
import lite.sqlite.server.storage.io.RandomAccessFileIO;
import lite.sqlite.testing.RecordingIO.Call;
import lite.sqlite.testing.RecordingIO.Op;

class RecordingIOTest {

    @TempDir
    Path dir;

    @Test
    void keepsCallOrderAndCountsForcesPerFile() throws IOException {
        RecordingIO io = new RecordingIO(RandomAccessFileIO.PROVIDER);
        try (FileIO a = io.open(dir.resolve("a.log")); FileIO b = io.open(dir.resolve("b.tbl"))) {
            a.write(0, ByteBuffer.wrap(new byte[3]));
            b.write(8, ByteBuffer.wrap(new byte[5]));
            a.force();
            b.force();
            b.force();
        }

        assertEquals(List.of(
                new Call("a.log", Op.WRITE, 0, 3),
                new Call("b.tbl", Op.WRITE, 8, 5),
                new Call("a.log", Op.FORCE, -1, 0),
                new Call("b.tbl", Op.FORCE, -1, 0),
                new Call("b.tbl", Op.FORCE, -1, 0)), io.calls());
        assertEquals(1, io.count("a.log", Op.FORCE));
        assertEquals(2, io.countSuffix(".tbl", Op.FORCE));
    }

    @Test
    void injectedForceFaultHitsOnlyTheNamedFile() throws IOException {
        RecordingIO io = new RecordingIO(RandomAccessFileIO.PROVIDER);
        io.failForceOf("wal.log");
        try (FileIO wal = io.open(dir.resolve("wal.log")); FileIO tbl = io.open(dir.resolve("t.tbl"))) {
            tbl.force();
            assertThrows(IOException.class, wal::force);
            io.failForceOf(null);
            wal.force();
        }
        assertEquals(2, io.count("wal.log", Op.FORCE), "the failed attempt is recorded too");
    }
}
