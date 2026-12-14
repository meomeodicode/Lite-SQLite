package lite.sqlite.testing;

import java.io.Closeable;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.SplittableRandom;
import java.util.TreeMap;
import java.util.TreeSet;

import lite.sqlite.server.storage.io.FileIO;
import lite.sqlite.server.storage.io.FileIOProvider;

/**
 * A {@link FileIOProvider} that can lose power (spec T0.2).
 *
 * <p>Each file has two layers. The durable layer is the real file in the test's directory, so
 * {@code Files.exists} and a reopen with the production provider see exactly what survived. The
 * volatile layer holds every write since the last {@link FileIO#force}, like an OS page cache:
 * reads see it, {@code force} moves it to the durable layer, and a crash drops it.
 *
 * <p>Three ways to crash:
 * <ul>
 *   <li>{@link #crash}: power loss, nothing unforced survives. The disk is unusable afterwards.
 *   <li>{@link #imageAfterPowerLoss}: what one possible power loss would leave, written to another
 *       directory. This disk keeps running, so one workload can be checked at every operation (R-9).
 *   <li>{@link #killProcess}: only the process dies. The page cache, and so every write, is kept.
 * </ul>
 *
 * <p>Nothing here calls the real fsync: it would prove nothing about a simulated crash and is slow.
 */
public final class SimulatedDisk implements FileIOProvider {

    /** Writes tear at this boundary, the smallest unit a disk writes atomically. */
    public static final int SECTOR = 512;

    /** What {@link #crashTearing} kept: the first {@code keptBytes} of a {@code length}-byte write at {@code position}. */
    public record TornWrite(Path file, long position, int length, int keptBytes) {}

    public enum Kind { WRITE, FORCE, TRUNCATE, RENAME }

    /** An operation about to run. {@code number} counts from 1; with a seed it identifies a crash point. */
    public record Operation(long number, Kind kind, Path file) {}

    /** Runs before each operation, when its effect is not visible yet. May crash this disk or take images of it. */
    @FunctionalInterface
    public interface Hook {
        void before(Operation operation) throws IOException;
    }

    /** A change the running process sees but no force has made durable. */
    private sealed interface Pending permits Write, Truncate {}

    private record Write(long position, byte[] bytes) implements Pending {
        long end() {
            return position + bytes.length;
        }
    }

    private record Truncate(long size) implements Pending {}

    private final Map<Path, FileState> files = new TreeMap<>();
    /** Lock file to its holder. Kept here, not on the real file: a crashed engine never closes its lock (R-7). */
    private final Map<Path, Object> locks = new HashMap<>();
    private boolean crashed;
    private int forceCount;
    private Hook hook = operation -> {};
    private long operationCount;
    /** Grows at every {@link #killProcess}; a handle from an earlier process is dead. */
    private int process;

    public synchronized void beforeEachOperation(Hook hook) {
        this.hook = hook;
    }

    /** Writes, forces, truncates and renames so far. */
    public synchronized long operationCount() {
        return operationCount;
    }

    private void announce(Kind kind, Path file) throws IOException {
        checkPower();
        hook.before(new Operation(++operationCount, kind, file));
        checkPower(); // the hook may have cut the power
    }

    @Override
    public synchronized FileIO open(Path file) throws IOException {
        checkPower();
        Path key = file.toAbsolutePath().normalize();
        FileState state = files.get(key);
        if (state == null) {
            state = new FileState(key);
            files.put(key, state);
        }
        return new Handle(state);
    }

    /**
     * Renames {@code from} over {@code to}. Simplification: the rename itself is durable at once
     * (the D-004 directory-fsync gap is not modelled). The file's unforced writes travel with it,
     * so a crash after renaming an unforced file leaves {@code to} without that data: the classic
     * "rename before fsync" bug, which the catalog's force exists to prevent.
     */
    @Override
    public synchronized void replace(Path from, Path to) throws IOException {
        announce(Kind.RENAME, to);
        Path fromKey = from.toAbsolutePath().normalize();
        Path toKey = to.toAbsolutePath().normalize();
        FileState target = files.remove(toKey);
        if (target != null) {
            target.closeDurable();
        }
        FileState moving = files.remove(fromKey);
        if (moving != null) {
            moving.closeDurable();
        }
        Files.move(fromKey, toKey, StandardCopyOption.REPLACE_EXISTING);
        if (moving != null) {
            moving.reopenAt(toKey);
            files.put(toKey, moving);
        }
    }

    @Override
    public synchronized Closeable lock(Path file) throws IOException {
        checkPower();
        Path key = file.toAbsolutePath().normalize();
        Object holder = new Object();
        if (locks.putIfAbsent(key, holder) != null) {
            throw new IOException("SimulatedDisk: " + key + " is locked");
        }
        return () -> {
            synchronized (SimulatedDisk.this) {
                locks.remove(key, holder);
            }
        };
    }

    /**
     * Writes into {@code target} what the disk could hold if the power failed right now, and leaves
     * this disk as it is. Forced changes are always there. Of the unforced ones, each 512-byte sector
     * independently keeps the first n of its writes, so writes can be lost, torn or reordered; each
     * truncate may be lost too. {@code seed} picks the outcome and repeats it. A quarter of the seeds
     * keep nothing and a quarter keep everything, because both are common in practice.
     */
    public synchronized void imageAfterPowerLoss(long seed, Path target) throws IOException {
        checkPower();
        // Not java.util.Random: its first value is nearly the same for all small seeds, so mode never varied.
        SplittableRandom random = new SplittableRandom(seed);
        int mode = random.nextInt(4);
        Survival survival = switch (mode) {
            case 0 -> options -> 0;
            case 1 -> options -> options;
            default -> options -> random.nextInt(options + 1);
        };
        Files.createDirectories(target);
        Set<Path> directories = new TreeSet<>();
        for (Path file : files.keySet()) {
            directories.add(file.getParent());
        }
        for (Path directory : directories) {
            try (DirectoryStream<Path> entries = Files.newDirectoryStream(directory, Files::isRegularFile)) {
                for (Path file : entries) { // files this disk never opened are durable as they are
                    if (!files.containsKey(file)) {
                        Files.copy(file, target.resolve(file.getFileName()));
                    }
                }
            }
        }
        for (FileState state : files.values()) {
            Files.write(target.resolve(state.path.getFileName()), state.surviving(survival), StandardOpenOption.CREATE_NEW);
        }
    }

    /** How many of {@code options} changes, in order, reached the disk: 0 to {@code options}. */
    @FunctionalInterface
    private interface Survival {
        int keep(int options);
    }

    /**
     * The process dies but the machine does not: unforced writes stay in the page cache, where the
     * next process reads them, and the locks are released. Handles opened before this call fail.
     */
    public synchronized void killProcess() throws IOException {
        checkPower();
        process++;
        locks.clear();
    }

    /** Power loss: every unforced write is gone, and every later operation through this disk fails. */
    public synchronized void crash() throws IOException {
        for (FileState state : files.values()) {
            state.pending.clear();
        }
        powerOff();
    }

    /**
     * Power loss in the middle of one unforced write: a sector-aligned prefix of it (possibly empty,
     * never all of it) reaches the disk, and every other unforced write is lost. The victim is
     * chosen by {@code random}, so a seed reproduces the crash. Returns null when nothing was pending.
     */
    public synchronized TornWrite crashTearing(Random random) throws IOException {
        List<FileState> withPending = new ArrayList<>();
        for (FileState state : files.values()) {
            if (!state.writes().isEmpty()) {
                withPending.add(state);
            }
        }
        TornWrite torn = null;
        if (!withPending.isEmpty()) {
            FileState state = withPending.get(random.nextInt(withPending.size()));
            List<Write> writes = state.writes();
            Write victim = writes.get(random.nextInt(writes.size()));
            int sectors = (victim.bytes.length - 1) / SECTOR; // full sectors strictly before the last byte
            int kept = sectors == 0 ? 0 : random.nextInt(sectors + 1) * SECTOR;
            state.writeDurable(victim.position, victim.bytes, kept);
            torn = new TornWrite(state.path, victim.position, victim.bytes.length, kept);
        }
        crash();
        return torn;
    }

    /** Number of {@code force} calls so far, across all files. */
    public synchronized int forceCount() {
        return forceCount;
    }

    private void powerOff() throws IOException {
        crashed = true;
        locks.clear();
        for (FileState state : files.values()) {
            state.closeDurable();
        }
    }

    private void checkPower() throws IOException {
        if (crashed) {
            throw new IOException("SimulatedDisk: power is off");
        }
    }

    /** One file's two layers; outlives handles, the way the page cache outlives a close. */
    private final class FileState {
        Path path;
        final List<Pending> pending = new ArrayList<>();
        RandomAccessFile durable;

        FileState(Path path) throws IOException {
            this.path = path;
            this.durable = new RandomAccessFile(path.toFile(), "rw");
        }

        List<Write> writes() {
            return pending.stream().filter(Write.class::isInstance).map(Write.class::cast).toList();
        }

        long size() throws IOException {
            long size = durable.length();
            for (Pending p : pending) {
                size = switch (p) {
                    case Write w -> Math.max(size, w.end());
                    case Truncate t -> Math.min(size, t.size);
                };
            }
            return size;
        }

        int read(long position, ByteBuffer dst) throws IOException {
            long size = size();
            if (position >= size) {
                return -1;
            }
            int n = (int) Math.min(dst.remaining(), size - position);
            byte[] buf = new byte[n];
            long durableLen = durable.length();
            if (position < durableLen) {
                durable.seek(position);
                durable.readFully(buf, 0, (int) Math.min(n, durableLen - position));
            }
            for (Pending p : pending) { // in order, so later changes win
                switch (p) {
                    case Write w -> {
                        long from = Math.max(position, w.position);
                        long to = Math.min(position + n, w.end());
                        if (from < to) {
                            System.arraycopy(w.bytes, (int) (from - w.position), buf, (int) (from - position), (int) (to - from));
                        }
                    }
                    case Truncate t -> { // bytes past the cut read as zeros if the file grows again
                        if (t.size < position + n) {
                            Arrays.fill(buf, (int) Math.max(0, t.size - position), n, (byte) 0);
                        }
                    }
                }
            }
            dst.put(buf);
            return n;
        }

        void write(long position, ByteBuffer src) {
            byte[] bytes = new byte[src.remaining()];
            src.get(bytes);
            pending.add(new Write(position, bytes));
        }

        void truncate(long size) {
            pending.add(new Truncate(size));
        }

        void force() throws IOException {
            for (Pending p : pending) {
                switch (p) {
                    case Write w -> writeDurable(w.position, w.bytes, w.bytes.length);
                    case Truncate t -> {
                        if (durable.length() > t.size) {
                            durable.setLength(t.size);
                        }
                    }
                }
            }
            pending.clear();
            forceCount++;
        }

        /** The durable bytes plus the unforced changes that {@code survival} keeps. */
        byte[] surviving(Survival survival) throws IOException {
            int length = (int) durable.length();
            long capacity = length;
            Map<Long, Integer> writesLeft = new TreeMap<>(); // sector number to writes that landed there
            for (Write w : writes()) {
                capacity = Math.max(capacity, w.end());
                for (long sector = w.position / SECTOR; sector * SECTOR < w.end(); sector++) {
                    writesLeft.merge(sector, 1, Integer::sum);
                }
            }
            writesLeft.replaceAll((sector, count) -> survival.keep(count));

            byte[] bytes = new byte[Math.toIntExact(capacity)];
            durable.seek(0);
            durable.readFully(bytes, 0, length);
            for (Pending p : pending) {
                switch (p) {
                    case Write w -> {
                        for (long sector = w.position / SECTOR; sector * SECTOR < w.end(); sector++) {
                            if (writesLeft.merge(sector, -1, Integer::sum) < 0) {
                                continue; // this write, and every later one to the sector, was lost
                            }
                            int from = (int) Math.max(w.position, sector * SECTOR);
                            int to = (int) Math.min(w.end(), (sector + 1) * SECTOR);
                            System.arraycopy(w.bytes, (int) (from - w.position), bytes, from, to - from);
                            length = Math.max(length, to);
                        }
                    }
                    case Truncate t -> {
                        if (survival.keep(1) == 1 && t.size < length) {
                            Arrays.fill(bytes, (int) t.size, length, (byte) 0);
                            length = (int) t.size;
                        }
                    }
                }
            }
            return Arrays.copyOf(bytes, length);
        }

        void writeDurable(long position, byte[] bytes, int length) throws IOException {
            if (length > 0) {
                durable.seek(position);
                durable.write(bytes, 0, length);
            }
        }

        void reopenAt(Path newPath) throws IOException {
            this.path = newPath;
            this.durable = new RandomAccessFile(newPath.toFile(), "rw");
        }

        void closeDurable() throws IOException {
            durable.close();
        }
    }

    private final class Handle implements FileIO {
        private final FileState state;
        private final int openedBy = process;

        Handle(FileState state) {
            this.state = state;
        }

        private void checkAlive() throws IOException {
            checkPower();
            if (openedBy != process) {
                throw new IOException("SimulatedDisk: the process that opened this file was killed");
            }
        }

        private void announce(Kind kind) throws IOException {
            checkAlive();
            SimulatedDisk.this.announce(kind, state.path);
            checkAlive();
        }

        @Override
        public int read(long position, ByteBuffer dst) throws IOException {
            synchronized (SimulatedDisk.this) {
                checkAlive();
                return state.read(position, dst);
            }
        }

        @Override
        public void write(long position, ByteBuffer src) throws IOException {
            synchronized (SimulatedDisk.this) {
                announce(Kind.WRITE);
                state.write(position, src);
            }
        }

        @Override
        public long size() throws IOException {
            synchronized (SimulatedDisk.this) {
                checkAlive();
                return state.size();
            }
        }

        @Override
        public void force() throws IOException {
            synchronized (SimulatedDisk.this) {
                announce(Kind.FORCE);
                state.force();
            }
        }

        @Override
        public void truncate(long size) throws IOException {
            synchronized (SimulatedDisk.this) {
                announce(Kind.TRUNCATE);
                state.truncate(size);
            }
        }

        @Override
        public void close() {
            // Unforced writes stay in the volatile layer: closing a file does not sync it.
        }
    }
}
