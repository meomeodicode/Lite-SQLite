package lite.sqlite.server.wal;

import java.io.IOException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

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
 */
public final class Recovery {

    private final FileManager files;
    /** Blocks that lack committed changes, with every committed change to them in log order. */
    private final Map<Block, List<WalEntry>> behind;

    private Recovery(FileManager files, Map<Block, List<WalEntry>> behind) {
        this.files = files;
        this.behind = behind;
    }

    /**
     * Finds the pages that lack committed changes and proves that the changes can be applied. Throws,
     * naming the file and position, when the log does not fit the catalog or the pages.
     *
     * @param tableFiles file name of every table in the catalog
     */
    public static Recovery check(List<WalEntry> log, Set<String> tableFiles, FileManager files) throws IOException {
        Map<Block, List<WalEntry>> behind = new LinkedHashMap<>();
        for (Map.Entry<Block, List<WalEntry>> page : committedChangesByBlock(log).entrySet()) {
            Block block = page.getKey();
            if (!tableFiles.contains(block.getFileName())) {
                throw new IllegalStateException("wal.log has a committed change for " + block.getFileName() + " (LSN "
                        + page.getValue().get(0).lsn() + "), which is not a table in the catalog; refusing to start");
            }
            try {
                if (recoveredPage(files, block, page.getValue()) != null) {
                    behind.put(block, page.getValue());
                }
            } catch (CorruptPageException e) {
                // Left as it is: every statement that reads the page reports it. T043 rebuilds it (D-023).
                System.err.println("WARNING: " + e.getMessage() + "; not recovered");
            }
        }
        return new Recovery(files, behind);
    }

    /** Writes the recovered pages. No fsync: until a later one, the log still holds every change. */
    public void apply() throws IOException {
        for (Map.Entry<Block, List<WalEntry>> page : behind.entrySet()) {
            Page recovered = recoveredPage(files, page.getKey(), page.getValue());
            if (recovered != null) {
                files.write(page.getKey(), recovered);
            }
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
     * The page on disk with the changes it lacks, or null when it lacks none. A block past the end of
     * the file reads as an empty page, so a lost block needs no special case.
     */
    private static Page recoveredPage(FileManager files, Block block, List<WalEntry> changes) throws IOException {
        Page page = new Page();
        files.read(block, page);
        long pageLsn = page.getLong(Page.PAGE_LSN_OFFSET);
        if (changes.get(changes.size() - 1).lsn() <= pageLsn) {
            return null;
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
        return page;
    }
}
