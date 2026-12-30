package lite.sqlite.server.storage.io;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Random;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** The {@link FileIO} contract, checked against a plain byte array with seeded random operations. */
@DisplayName("RandomAccessFileIO contract")
class RandomAccessFileIOTest {

    private static final int MAX_POSITION = 3 << 20;

    @TempDir
    Path tempDir;

    @Test
    @DisplayName("reads, writes, truncates and reopens behave like a byte array")
    void matchesAByteArray() throws IOException {
        for (long seed = 0; seed < 20; seed++) {
            run(seed, tempDir.resolve("plain-" + seed));
        }
    }

    @Test
    @DisplayName("the same on a thread that is interrupted the whole time")
    void matchesAByteArrayWhileInterrupted() throws IOException {
        Thread.currentThread().interrupt();
        try {
            for (long seed = 100; seed < 110; seed++) {
                run(seed, tempDir.resolve("interrupted-" + seed));
            }
            assertTrue(Thread.currentThread().isInterrupted());
        } finally {
            Thread.interrupted();
        }
    }

    @Test
    @DisplayName("a closed file throws IOException")
    void closedFileThrows() throws IOException {
        FileIO file = RandomAccessFileIO.PROVIDER.open(tempDir.resolve("closed"));
        file.close();

        assertThrows(IOException.class, () -> file.write(0, ByteBuffer.wrap(new byte[1])));
        assertThrows(IOException.class, () -> file.read(0, ByteBuffer.allocate(1)));
        assertThrows(IOException.class, file::force);
    }

    private static void run(long seed, Path path) throws IOException {
        Random random = new Random(seed);
        byte[] model = new byte[0];
        FileIO file = RandomAccessFileIO.PROVIDER.open(path);
        try {
            for (int step = 0; step < 300; step++) {
                String at = "seed " + seed + ", step " + step;
                // Now and then far past 1 MiB, so one transfer cannot be assumed to fit any internal buffer.
                int scale = random.nextInt(50) == 0 ? MAX_POSITION / 2 : 3000;
                int position = random.nextInt(model.length + 2000);
                int length = random.nextInt(8) == 0 ? 0 : random.nextInt(scale);
                switch (random.nextInt(6)) {
                    case 0, 1 -> {
                        byte[] data = new byte[length];
                        random.nextBytes(data);
                        ByteBuffer src = buffer(random, data, true);
                        int limit = src.limit();
                        file.write(position, src);
                        assertEquals(limit, src.position(), at + ": source not consumed");
                        assertEquals(limit, src.limit(), at);
                        if (length > 0) { // an empty write does not grow the file
                            model = Arrays.copyOf(model, Math.max(model.length, position + length));
                            System.arraycopy(data, 0, model, position, length);
                        }
                    }
                    case 2, 3 -> {
                        ByteBuffer dst = buffer(random, new byte[length], false);
                        int start = dst.position();
                        int expected = length == 0 ? 0
                                : position >= model.length ? -1 : Math.min(length, model.length - position);
                        assertEquals(expected, file.read(position, dst), at + ": read " + length + " at " + position);
                        int read = Math.max(expected, 0);
                        assertEquals(start + read, dst.position(), at);
                        byte[] got = new byte[read];
                        dst.get(start, got);
                        byte[] want = read == 0 ? new byte[0] : Arrays.copyOfRange(model, position, position + read);
                        assertArrayEquals(want, got, at);
                    }
                    case 4 -> {
                        int size = random.nextInt(model.length + 1000); // past the end changes nothing
                        file.truncate(size);
                        model = Arrays.copyOf(model, Math.min(size, model.length));
                    }
                    default -> {
                        file.force();
                        if (random.nextBoolean()) {
                            file.close();
                            file = RandomAccessFileIO.PROVIDER.open(path);
                        }
                    }
                }
                assertEquals(model.length, file.size(), at + ": size");
            }
            assertArrayEquals(model, Files.readAllBytes(path), "seed " + seed);
        } finally {
            file.close();
        }
    }

    /**
     * The bytes of {@code data} as the remaining part of a buffer of a random kind: heap, direct, a slice
     * with an array offset, or (for a source) read-only, with unrelated bytes on both sides.
     */
    private static ByteBuffer buffer(Random random, byte[] data, boolean source) {
        int before = random.nextInt(5);
        int after = random.nextInt(5);
        int total = before + data.length + after;
        int kind = random.nextInt(source ? 4 : 3);
        ByteBuffer buffer = switch (kind) {
            case 1 -> ByteBuffer.allocateDirect(total);
            case 2 -> ByteBuffer.allocate(total + 7).position(7).slice(); // arrayOffset 7
            default -> ByteBuffer.allocate(total);
        };
        buffer.put(before, data);
        buffer.position(before).limit(before + data.length);
        if (kind == 3) {
            buffer = buffer.asReadOnlyBuffer();
        }
        return buffer;
    }
}
