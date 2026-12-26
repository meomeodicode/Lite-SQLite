package lite.sqlite.server.wal;

import java.io.IOException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

import lite.sqlite.server.storage.Block;
import lite.sqlite.server.storage.CorruptPageException;
import lite.sqlite.server.storage.Page;
import lite.sqlite.server.storage.filemanager.FileManager;
import lite.sqlite.server.storage.record.PageLog;
import lite.sqlite.server.storage.record.SlottedRecordPage;
import lite.sqlite.server.wal.WalRecord.Commit;
import lite.sqlite.server.wal.WalRecord.PageChange;

/**
 * Brings the table files up to date with the log when a database opens. A commit makes only the log
 * durable, so after a crash a page may lack committed changes; they are applied again here.
 *
 * <p>Two passes (D-027). {@link #check} works out every page in memory and writes nothing, so a
 * database it refuses is left exactly as it was. {@link #apply} repeats the work and writes the pages.
 * The log must be forced between the two: it may have been read from the OS cache only, and a page must
 * never reach the disk before the records of its changes (WAL rule, research R-2).
 *
 * <p>Both passes may run any number of times: a page holds the LSN of its last change, and changes at
 * or below it are skipped.
 *
 * <p>Every page of every table is checked (data-model.md "Page check"):
 * <ul>
 *   <li>Current or Behind: checksum good; the changes after its LSN are applied.
 *   <li>Missing: past the end of the file; read as an empty page, then the same.
 *   <li>Half-written: checksum bad; rebuilt from an empty page with its whole history (D-023).
 *   <li>Lost: checksum bad and the history does not rebuild it. Refused.
 *   <li>Ahead: checksum good and its LSN past the end of the log, so the log lost changes the page
 *       holds, and new records would reuse their LSNs. Refused (FR-013).
 * </ul>
 * Reading every page makes opening take time in proportion to the database: fine without a checkpoint.
 */
public final class Recovery {

    private final FileManager files;
    /** Blocks that lack committed changes, with every committed change to them in log order. */
    private final Map<Block, List<WalEntry>> behind;
    /** Blocks among them whose page on disk is half-written: rebuilt from an empty page. */
    private final Set<Block> halfWritten;

    private Recovery(FileManager files, Map<Block, List<WalEntry>> behind, Set<Block> halfWritten) {
        this.files = files;
        this.behind = behind;
        this.halfWritten = halfWritten;
    }

    /**
     * Finds the pages that lack committed changes and proves that the changes can be applied. Throws,
     * naming the file and position, when the log is damaged or does not fit the catalog or the pages.
     *
     * @param tableFiles file name of every table in the catalog
     */
    public static Recovery check(WalReader.Result log, Set<String> tableFiles, FileManager files) throws IOException {
        if (log.state() == WalReader.State.DAMAGED) {
            throw new IllegalStateException(WalWriter.damageMessage(log));
        }
        Map<Block, List<WalEntry>> history = committedChangesByBlock(log.entries());
        Map<String, Integer> blocks = new TreeMap<>();
        for (String file : tableFiles) {
            blocks.put(file, files.getBlockCount(file));
        }
        for (Map.Entry<Block, List<WalEntry>> page : history.entrySet()) {
            Block block = page.getKey();
            if (!tableFiles.contains(block.getFileName())) {
                throw new IllegalStateException("wal.log has a committed change for " + block.getFileName() + " (LSN "
                        + page.getValue().get(0).lsn() + "), which is not a table in the catalog; refusing to start");
            }
            blocks.merge(block.getFileName(), block.getBlockNum() + 1, Math::max); // Missing blocks
        }

        Map<Block, List<WalEntry>> behind = new LinkedHashMap<>();
        Set<Block> halfWritten = new HashSet<>();
        for (Map.Entry<String, Integer> file : blocks.entrySet()) {
            for (int blockNum = 0; blockNum < file.getValue(); blockNum++) {
                Block block = new Block(file.getKey(), blockNum);
                List<WalEntry> changes = history.getOrDefault(block, List.of());
                Page page = new Page();
                try {
                    files.read(block, page);
                } catch (CorruptPageException e) {
                    if (changes.isEmpty()) {
                        throw lost(block, "wal.log holds no change to it");
                    }
                    try {
                        replay(new Page(), block, changes);
                    } catch (IllegalStateException doesNotReplay) {
                        throw lost(block, "its history in wal.log does not rebuild it (" + doesNotReplay.getMessage() + ")");
                    }
                    halfWritten.add(block);
                    behind.put(block, changes);
                    continue;
                }
                long pageLsn = page.getLong(Page.PAGE_LSN_OFFSET);
                if (pageLsn > log.validEnd()) {
                    throw new IllegalStateException(block.getFileName() + " block " + blockNum + " is ahead of wal.log: its page LSN is "
                            + pageLsn + " but the log ends at " + log.validEnd() + ", so the log lost changes; refusing to start");
                }
                if (!changes.isEmpty() && replay(page, block, changes)) {
                    behind.put(block, changes);
                }
            }
        }
        for (Block block : halfWritten) {
            System.err.println("WARNING: " + block.getFileName() + " block " + block.getBlockNum()
                    + " is half-written; rebuilding it from wal.log");
        }
        return new Recovery(files, behind, halfWritten);
    }

    private static IllegalStateException lost(Block block, String why) {
        return new IllegalStateException(block.getFileName() + " block " + block.getBlockNum()
                + " fails its checksum and cannot be rebuilt: " + why + "; refusing to start");
    }

    /** Writes the recovered pages. No fsync: until a later one, the log still holds every change. */
    public void apply() throws IOException {
        for (Map.Entry<Block, List<WalEntry>> entry : behind.entrySet()) {
            Block block = entry.getKey();
            Page page = new Page();
            if (!halfWritten.contains(block)) {
                files.read(block, page);
            }
            replay(page, block, entry.getValue());
            files.write(block, page);
        }
    }

    /** A statement counts only if its COMMIT is in the log (FR-002). */
    private static Map<Block, List<WalEntry>> committedChangesByBlock(List<WalEntry> log) {
        Set<Long> committed = new HashSet<>();
        for (WalEntry entry : log) {
            if (entry.record() instanceof Commit commit) {
                committed.add(commit.statementId());
            }
        }
        Map<Block, List<WalEntry>> changes = new LinkedHashMap<>();
        for (WalEntry entry : log) {
            if (entry.record() instanceof PageChange change && committed.contains(change.statementId())) {
                changes.computeIfAbsent(new Block(change.file(), change.block()), b -> new ArrayList<>()).add(entry);
            }
        }
        return changes;
    }

    /**
     * Applies to {@code page} the changes after its LSN; false when it lacks none. Throws, naming the
     * block, when a change does not land in its logged slot (FR-005).
     */
    private static boolean replay(Page page, Block block, List<WalEntry> changes) {
        long pageLsn = page.getLong(Page.PAGE_LSN_OFFSET);
        if (changes.get(changes.size() - 1).lsn() <= pageLsn) {
            return false;
        }
        SlottedRecordPage records = new SlottedRecordPage(page, null, block, null); // redo works on raw rows: no schema
        for (WalEntry entry : changes) {
            if (entry.lsn() <= pageLsn) {
                continue;
            }
            PageChange change = (PageChange) entry.record();
            try {
                records.redo(PageLog.Op.valueOf(change.type().name()), change.slot(), change.bytes(), entry.lsn());
            } catch (RuntimeException e) {
                throw new IllegalStateException("Cannot recover " + block.getFileName() + " block " + block.getBlockNum()
                        + " from wal.log: " + e.getMessage() + "; refusing to start", e);
            }
        }
        return true;
    }
}
