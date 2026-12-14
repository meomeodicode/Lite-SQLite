package lite.sqlite.testing;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Random;
import java.util.Set;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import lite.sqlite.server.storage.io.FileIO;

/** T0.2 check: an unforced write is lost on a crash, a forced write survives, a torn write keeps a sector prefix. */
@DisplayName("SimulatedDisk")
class SimulatedDiskTest {

    private static final int PAGE = 4096;

    @TempDir
    Path dir;

    private static ByteBuffer page(int fill) {
        byte[] bytes = new byte[PAGE];
        Arrays.fill(bytes, (byte) fill);
        return ByteBuffer.wrap(bytes);
    }

    private static byte[] filled(int length, int fill) {
        byte[] bytes = new byte[length];
        Arrays.fill(bytes, (byte) fill);
        return bytes;
    }

    @Test
    @DisplayName("Unforced write is lost on crash")
    void unforcedWriteLost() throws IOException {
        SimulatedDisk disk = new SimulatedDisk();
        FileIO file = disk.open(dir.resolve("t.tbl"));
        file.write(0, page(0x11));

        disk.crash();

        assertEquals(0, Files.size(dir.resolve("t.tbl")));
    }

    @Test
    @DisplayName("Forced write survives crash")
    void forcedWriteSurvives() throws IOException {
        SimulatedDisk disk = new SimulatedDisk();
        FileIO file = disk.open(dir.resolve("t.tbl"));
        file.write(0, page(0x11));
        file.force();

        disk.crash();

        assertArrayEquals(filled(PAGE, 0x11), Files.readAllBytes(dir.resolve("t.tbl")));
        assertEquals(1, disk.forceCount());
    }

    @Test
    @DisplayName("Overwrite after force rolls back to the forced bytes on crash")
    void overwriteAfterForceRollsBack() throws IOException {
        SimulatedDisk disk = new SimulatedDisk();
        FileIO file = disk.open(dir.resolve("t.tbl"));
        file.write(0, page(0x11));
        file.force();
        file.write(0, page(0x22));

        disk.crash();

        assertArrayEquals(filled(PAGE, 0x11), Files.readAllBytes(dir.resolve("t.tbl")));
    }

    @Test
    @DisplayName("Before a crash, reads and size see unforced writes (page cache)")
    void readsSeeUnforcedWrites() throws IOException {
        SimulatedDisk disk = new SimulatedDisk();
        FileIO file = disk.open(dir.resolve("t.tbl"));
        file.write(0, page(0x11));
        file.force();
        file.write(PAGE, page(0x33));
        file.write(100, ByteBuffer.wrap(filled(10, 0x22)));

        assertEquals(2L * PAGE, file.size());
        ByteBuffer first = ByteBuffer.allocate(PAGE);
        assertEquals(PAGE, file.read(0, first));
        byte[] expected = filled(PAGE, 0x11);
        Arrays.fill(expected, 100, 110, (byte) 0x22);
        assertArrayEquals(expected, first.array());
        ByteBuffer second = ByteBuffer.allocate(PAGE);
        file.read(PAGE, second);
        assertArrayEquals(filled(PAGE, 0x33), second.array());
        assertEquals(-1, file.read(2L * PAGE, ByteBuffer.allocate(1)));
        disk.crash(); // releases the durable handle so @TempDir can be deleted
    }

    @Test
    @DisplayName("Unforced writes survive closing and reopening the file, but not a crash")
    void closeDoesNotSync() throws IOException {
        SimulatedDisk disk = new SimulatedDisk();
        FileIO file = disk.open(dir.resolve("t.tbl"));
        file.write(0, page(0x11));
        file.close();

        FileIO again = disk.open(dir.resolve("t.tbl"));
        assertEquals(PAGE, again.size());

        disk.crash();
        assertEquals(0, Files.size(dir.resolve("t.tbl")));
    }

    @Test
    @DisplayName("Every operation fails after the power is off")
    void operationsFailAfterCrash() throws IOException {
        SimulatedDisk disk = new SimulatedDisk();
        FileIO file = disk.open(dir.resolve("t.tbl"));
        disk.crash();

        assertThrows(IOException.class, () -> file.write(0, page(0x11)));
        assertThrows(IOException.class, () -> file.read(0, ByteBuffer.allocate(1)));
        assertThrows(IOException.class, file::force);
        assertThrows(IOException.class, () -> disk.open(dir.resolve("other.tbl")));
    }

    @Test
    @DisplayName("Torn write keeps a sector-aligned strict prefix of new bytes, old bytes after it (seeds 0..99)")
    void tornWriteKeepsSectorPrefix() throws IOException {
        boolean sawPartial = false;
        for (int seed = 0; seed < 100; seed++) {
            Path f = dir.resolve("t" + seed + ".tbl");
            SimulatedDisk disk = new SimulatedDisk();
            FileIO file = disk.open(f);
            file.write(0, page(0x11));
            file.force();
            file.write(0, page(0x22));

            SimulatedDisk.TornWrite torn = disk.crashTearing(new Random(seed));

            assertNotNull(torn, "seed " + seed);
            int kept = torn.keptBytes();
            assertEquals(0, kept % SimulatedDisk.SECTOR, "seed " + seed + ": tear not on a sector boundary");
            assertTrue(kept < PAGE, "seed " + seed + ": a torn write must not land whole");
            byte[] expected = filled(PAGE, 0x11);
            Arrays.fill(expected, 0, kept, (byte) 0x22);
            assertArrayEquals(expected, Files.readAllBytes(f), "seed " + seed);
            sawPartial |= kept > 0;
        }
        assertTrue(sawPartial, "100 seeds never kept part of the write; the tear is not exercised");
    }

    // ---- slice B (FR-015, research R-9) ----

    private static byte[] contents(FileIO file) throws IOException {
        ByteBuffer all = ByteBuffer.allocate((int) file.size());
        file.read(0, all);
        return all.array();
    }

    /** The bytes of t.tbl in the image taken with {@code seed}. */
    private byte[] image(SimulatedDisk disk, long seed) throws IOException {
        Path target = dir.resolve("image" + seed);
        disk.imageAfterPowerLoss(seed, target);
        return Files.readAllBytes(target.resolve("t.tbl"));
    }

    @Test
    @DisplayName("The hook runs before every write, force, truncate and rename, numbered from 1, and sees the state before it")
    void hookRunsBeforeEveryOperation() throws IOException {
        SimulatedDisk disk = new SimulatedDisk();
        List<String> seen = new ArrayList<>();
        FileIO file = disk.open(dir.resolve("a"));
        disk.beforeEachOperation(op -> seen.add(op.number() + " " + op.kind() + " " + op.file().getFileName()
                + " size=" + Files.size(dir.resolve("a")) + "/" + file.size()));

        file.write(0, page(0x11));
        file.read(0, ByteBuffer.allocate(1)); // a read changes nothing, so it is not a crash point
        file.force();
        file.truncate(SimulatedDisk.SECTOR);
        file.force();
        disk.beforeEachOperation(op -> seen.add(op.number() + " " + op.kind() + " " + op.file().getFileName()));
        disk.replace(dir.resolve("a"), dir.resolve("b"));

        assertEquals(List.of("1 WRITE a size=0/0", "2 FORCE a size=0/4096", "3 TRUNCATE a size=4096/4096",
                "4 FORCE a size=4096/512", "5 RENAME b"), seen);
        assertEquals(5, disk.operationCount());
        disk.crash();
    }

    @Test
    @DisplayName("A hook that cuts the power stops the operation it ran before")
    void hookCanCutThePower() throws IOException {
        SimulatedDisk disk = new SimulatedDisk();
        FileIO file = disk.open(dir.resolve("t.tbl"));
        disk.beforeEachOperation(op -> {
            if (op.number() == 2) {
                disk.crash();
            }
        });
        file.write(0, page(0x11));

        assertThrows(IOException.class, file::force);
        assertEquals(0, Files.size(dir.resolve("t.tbl")));
    }

    @Test
    @DisplayName("Image: each unforced sector survives or not on its own; forced bytes always do; a seed repeats")
    void anySubsetOfSectorsCanSurvive() throws IOException {
        SimulatedDisk disk = new SimulatedDisk();
        FileIO file = disk.open(dir.resolve("t.tbl"));
        file.write(0, page(0x11));
        file.force();
        file.write(0, page(0x22));

        Set<String> patterns = new HashSet<>();
        for (int seed = 0; seed < 200; seed++) {
            byte[] bytes = image(disk, seed);
            assertEquals(PAGE, bytes.length, "seed " + seed);
            StringBuilder pattern = new StringBuilder();
            for (int at = 0; at < PAGE; at += SimulatedDisk.SECTOR) {
                byte[] sector = Arrays.copyOfRange(bytes, at, at + SimulatedDisk.SECTOR);
                assertTrue(Arrays.equals(sector, filled(SimulatedDisk.SECTOR, 0x11))
                        || Arrays.equals(sector, filled(SimulatedDisk.SECTOR, 0x22)), "seed " + seed + ": torn inside a sector");
                pattern.append(sector[0] == 0x22 ? 'N' : 'o');
            }
            patterns.add(pattern.toString());
        }
        assertTrue(patterns.contains("oooooooo"), "nothing landed: never seen");
        assertTrue(patterns.contains("NNNNNNNN"), "everything landed: never seen");
        assertTrue(patterns.stream().anyMatch(p -> p.contains("oN")), "a later sector without an earlier one: never seen");
        assertTrue(patterns.size() > 50, "only " + patterns.size() + " different outcomes");

        disk.imageAfterPowerLoss(7, dir.resolve("again"));
        assertArrayEquals(Files.readAllBytes(dir.resolve("image7/t.tbl")), Files.readAllBytes(dir.resolve("again/t.tbl")));
        disk.crash();
    }

    @Test
    @DisplayName("Image: overlapping writes land in order within a sector, and each prefix can happen")
    void overlappingWritesKeepAPrefix() throws IOException {
        SimulatedDisk disk = new SimulatedDisk();
        FileIO file = disk.open(dir.resolve("t.tbl"));
        // Like log appends: three writes share one sector.
        file.write(0, ByteBuffer.wrap(filled(100, 1)));
        file.write(100, ByteBuffer.wrap(filled(100, 2)));
        file.write(50, ByteBuffer.wrap(filled(10, 3)));

        Set<String> outcomes = new HashSet<>();
        for (int seed = 0; seed < 200; seed++) {
            byte[] b = image(disk, seed);
            outcomes.add(b.length + (b.length > 50 ? ":" + b[50] : ""));
        }
        assertEquals(Set.of("0", "100:1", "200:1", "200:3"), outcomes);
        disk.crash();
    }

    @Test
    @DisplayName("Image: an unforced truncate may be lost, so old bytes can come back; a forced one may not")
    void unforcedTruncateCanBeLost() throws IOException {
        SimulatedDisk disk = new SimulatedDisk();
        FileIO file = disk.open(dir.resolve("t.tbl"));
        file.write(0, page(0x11));
        file.force();
        file.truncate(100);
        assertEquals(100, file.size(), "the running process sees the cut at once");

        Set<Integer> lengths = new HashSet<>();
        for (int seed = 0; seed < 50; seed++) {
            lengths.add(image(disk, seed).length);
        }
        assertEquals(Set.of(100, PAGE), lengths);

        file.write(200, ByteBuffer.wrap(filled(1, 0x22)));
        byte[] seen = contents(file);
        assertEquals(201, seen.length);
        assertEquals(0, seen[150], "growing again after a cut shows zeros, not the old bytes");

        file.force();
        for (int seed = 100; seed < 120; seed++) {
            assertArrayEquals(seen, image(disk, seed), "seed " + seed);
        }
        disk.crash();
        assertArrayEquals(seen, Files.readAllBytes(dir.resolve("t.tbl")));
    }

    @Test
    @DisplayName("Image: taking one does not disturb the running disk, and it holds files the engine has not opened")
    void imageLeavesTheRunningDiskAlone() throws IOException {
        Files.write(dir.resolve("untouched.tbl"), filled(10, 5));
        SimulatedDisk disk = new SimulatedDisk();
        FileIO file = disk.open(dir.resolve("t.tbl"));
        file.write(0, page(0x11));
        long operations = disk.operationCount();

        for (int seed = 0; seed < 20; seed++) {
            image(disk, seed);
        }

        assertArrayEquals(filled(10, 5), Files.readAllBytes(dir.resolve("image0/untouched.tbl")));
        assertEquals(operations, disk.operationCount());
        assertEquals(0, Files.size(dir.resolve("t.tbl")), "the image must not make anything durable here");
        assertArrayEquals(filled(PAGE, 0x11), contents(file));
        file.force();
        disk.crash();
        assertArrayEquals(filled(PAGE, 0x11), Files.readAllBytes(dir.resolve("t.tbl")));
    }

    @Test
    @DisplayName("Process kill: unforced writes stay readable, locks and old handles are gone, a later power loss still loses them")
    void processKillKeepsTheCache() throws IOException {
        SimulatedDisk disk = new SimulatedDisk();
        disk.lock(dir.resolve("db.lock"));
        FileIO old = disk.open(dir.resolve("t.tbl"));
        old.write(0, page(0x11));

        disk.killProcess();

        assertThrows(IOException.class, () -> old.write(0, page(0x22)), "a dead process cannot write");
        disk.lock(dir.resolve("db.lock")); // free again
        FileIO again = disk.open(dir.resolve("t.tbl"));
        assertArrayEquals(filled(PAGE, 0x11), contents(again));

        disk.crash();
        assertEquals(0, Files.size(dir.resolve("t.tbl")));
    }
}
