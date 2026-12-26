package lite.sqlite.server.wal;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import lite.sqlite.server.storage.io.FileIO;
import lite.sqlite.server.storage.io.RandomAccessFileIO;
import lite.sqlite.server.wal.WalRecord.Commit;
import lite.sqlite.server.wal.WalRecord.PageChange;
import lite.sqlite.testing.RecordingIO;
import lite.sqlite.testing.RecordingIO.Op;

class WalWriterTest {

    @TempDir
    Path dir;

    private Path walFile() {
        return dir.resolve(WalWriter.FILE_NAME);
    }

    private List<WalRecord> readBack() throws IOException {
        try (FileIO f = RandomAccessFileIO.PROVIDER.open(walFile())) {
            return WalReader.readAll(f).stream().map(WalEntry::record).toList();
        }
    }

    @Test
    void reopenCutsTornTailSoNewRecordsAreReadable() throws IOException {
        List<WalRecord> first = List.of(PageChange.insert(1, "t.tbl", 0, 0, new byte[] {1}), new Commit(1));
        try (WalWriter w = WalWriter.open(RandomAccessFileIO.PROVIDER, walFile())) {
            long lsn = 0;
            for (WalRecord r : first) {
                lsn = w.append(r);
            }
            w.forceUpTo(lsn);
        }
        long validEnd = Files.size(walFile());
        byte[] torn = Arrays.copyOf(WalCodec.encode(PageChange.insert(2, "t.tbl", 0, 1, new byte[50])), 30);
        Files.write(walFile(), torn, java.nio.file.StandardOpenOption.APPEND);

        RecordingIO io = new RecordingIO(RandomAccessFileIO.PROVIDER);
        try (WalWriter w = WalWriter.open(io, walFile())) {
            assertEquals(validEnd, Files.size(walFile()), "the torn tail is cut on open (D-021)");
            assertEquals(List.of(new RecordingIO.Call("wal.log", Op.TRUNCATE, validEnd, 0),
                    new RecordingIO.Call("wal.log", Op.FORCE, -1, 0)), io.calls(), "the cut is forced");
            w.forceUpTo(w.append(new Commit(3)));
        }

        assertEquals(List.of(first.get(0), first.get(1), new Commit(3)), readBack());
    }

    @Test
    void statementIdsContinueAfterTheHighestInTheLog() throws IOException {
        try (WalWriter w = WalWriter.open(RandomAccessFileIO.PROVIDER, walFile())) {
            assertEquals(1, w.nextStatementId());
            w.forceUpTo(w.append(new Commit(41)));
        }
        try (WalWriter w = WalWriter.open(RandomAccessFileIO.PROVIDER, walFile())) {
            assertEquals(42, w.nextStatementId());
        }
    }

    @Test
    void forceIsANoOpWhenAlreadyDurable() throws IOException {
        RecordingIO io = new RecordingIO(RandomAccessFileIO.PROVIDER);
        try (WalWriter w = WalWriter.open(io, walFile())) {
            long lsn = w.append(new Commit(1));
            w.forceUpTo(lsn);
            long forces = io.count("wal.log", Op.FORCE);
            w.forceUpTo(lsn);
            w.forceUpTo(0);
            assertEquals(forces, io.count("wal.log", Op.FORCE));
            assertEquals(lsn, w.durableLsn());
        }
    }

    @Test
    void failedForceMakesTheWriterUnusable() throws IOException {
        RecordingIO io = new RecordingIO(RandomAccessFileIO.PROVIDER);
        try (WalWriter w = WalWriter.open(io, walFile())) {
            io.failForceOf("wal.log");
            long lsn = w.append(new Commit(1));
            assertThrows(IOException.class, () -> w.forceUpTo(lsn));
            io.failForceOf(null);
            assertThrows(IOException.class, () -> w.forceUpTo(lsn), "a retry must not report success");
            assertThrows(IOException.class, () -> w.append(new Commit(2)));
        }
    }

    @Test
    void lsnIsTheByteOffsetPastTheRecord() throws IOException {
        try (WalWriter w = WalWriter.open(RandomAccessFileIO.PROVIDER, walFile())) {
            long a = w.append(new Commit(1));
            long b = w.append(new Commit(2));
            assertEquals(17, a);
            assertEquals(34, b);
            w.forceUpTo(b);
        }
        assertEquals(34, Files.size(walFile()));
        assertEquals(34, ByteBuffer.wrap(Files.readAllBytes(walFile())).capacity());
    }

    /** FR-011, T041: a write past the size limit fails, changes nothing, and the log still opens. */
    @Test
    void writePastTheSizeLimitFailsAndChangesNothing() throws IOException {
        try (WalWriter w = WalWriter.open(RandomAccessFileIO.PROVIDER, walFile())) {
            w.setSizeLimit(60);
            long lsn = w.append(new Commit(1));
            lsn = w.append(new Commit(2)); // 34 bytes
            w.forceUpTo(lsn);
            long end = lsn;
            IOException full = assertThrows(IOException.class, () -> w.append(PageChange.insert(3, "t.tbl", 0, 0, new byte[20])));
            assertTrue(full.getMessage().contains("log is full"), full.getMessage());
            assertEquals(end, w.appendedLsn(), "nothing was buffered");
            assertEquals(end, w.append(new Commit(4)) - 17, "a record that fits is still accepted");
        }
        assertEquals(List.of(new Commit(1), new Commit(2)), readBack().subList(0, 2));
        try (WalWriter reopened = WalWriter.open(RandomAccessFileIO.PROVIDER, walFile())) {
            assertEquals(34, reopened.appendedLsn(), "the unforced record was dropped, the rest opens");
        }
    }

    /** D-026: the writer itself never cuts a DAMAGED log, whoever opens it. */
    @Test
    void damagedLogIsRefusedAndLeftAsItIs() throws IOException {
        try (WalWriter w = WalWriter.open(RandomAccessFileIO.PROVIDER, walFile())) {
            long lsn = 0;
            for (long id = 1; id <= 3; id++) {
                w.append(PageChange.insert(id, "t.tbl", 0, (int) id - 1, new byte[] {1}));
                lsn = w.append(new Commit(id));
            }
            w.forceUpTo(lsn);
        }
        byte[] bytes = Files.readAllBytes(walFile());
        bytes[12] ^= 0x01; // inside the first record; two intact commits follow
        Files.write(walFile(), bytes);

        IllegalStateException e = assertThrows(IllegalStateException.class,
                () -> WalWriter.open(RandomAccessFileIO.PROVIDER, walFile()).close());
        assertTrue(e.getMessage().contains("offset 0"), e.getMessage());
        assertEquals(List.of(), readBack(), "the reader stops at the damage");
        assertTrue(Arrays.equals(bytes, Files.readAllBytes(walFile())), "the log was changed");
    }
}
