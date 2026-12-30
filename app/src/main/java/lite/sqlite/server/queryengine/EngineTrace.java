package lite.sqlite.server.queryengine;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

import lite.sqlite.server.queryengine.EngineSnapshot.Access;
import lite.sqlite.server.queryengine.EngineSnapshot.CachedPage;
import lite.sqlite.server.queryengine.EngineSnapshot.LogLine;
import lite.sqlite.server.queryengine.EngineSnapshot.PageRef;
import lite.sqlite.server.queryengine.EngineSnapshot.TableInfo;
import lite.sqlite.server.storage.Block;
import lite.sqlite.server.storage.buffer.BufferPool;
import lite.sqlite.server.storage.index.TableIndex;
import lite.sqlite.server.storage.table.Table;
import lite.sqlite.server.wal.WalEntry;
import lite.sqlite.server.wal.WalRecord.PageChange;

/** Records what the last statement did, by listening to the pool and the log. Never affects the statement. */
final class EngineTrace {

    static final int LOG_LINES = 50;

    private final Set<PageRef> pagesRead = new LinkedHashSet<>();
    private final Deque<WalEntry> log = new ArrayDeque<>();
    /** Pages the last statement wrote log records for; not limited to the records still in {@code log}. */
    private final Set<PageRef> pagesChanged = new HashSet<>();
    /** Records after this LSN belong to the last statement. */
    private long statementStart;
    private Access access;

    EngineTrace(List<WalEntry> logBeforeOpen) {
        logBeforeOpen.forEach(this::logged);
        begin();
    }

    void begin() {
        pagesRead.clear();
        pagesChanged.clear();
        access = null;
        statementStart = log.isEmpty() ? 0 : log.getLast().lsn();
    }

    void pinned(Block block) {
        pagesRead.add(ref(block.getFileName(), block.getBlockNum()));
    }

    void logged(WalEntry entry) {
        if (log.size() == LOG_LINES) {
            log.removeFirst();
        }
        log.addLast(entry);
        if (entry.record() instanceof PageChange change) {
            pagesChanged.add(ref(change.file(), change.block()));
        }
    }

    void accessed(String table, String index, int tablePages) {
        access = new Access(table, index, tablePages);
    }

    EngineSnapshot snapshot(BufferPool pool, Collection<Table> tables) {
        List<CachedPage> cached = new ArrayList<>();
        pool.forEachCached((block, dirty) -> cached.add(new CachedPage(ref(block.getFileName(), block.getBlockNum()), dirty)));
        cached.sort(Comparator.comparing((CachedPage p) -> p.ref().table()).thenComparing(p -> p.ref().page()));

        List<LogLine> lines = log.stream().map(this::line).toList();
        List<TableInfo> infos = tables.stream()
                .map(t -> new TableInfo(t.getTableName(), List.copyOf(t.getSchema().getColumnNames()),
                        t.getIndexes().stream().map(TableIndex::getIndexName).toList()))
                .sorted(Comparator.comparing(TableInfo::name))
                .toList();
        return new EngineSnapshot(pool.getPoolSize(), List.copyOf(cached), List.copyOf(pagesRead), pagesChanged.size(), access,
                lines, infos);
    }

    private LogLine line(WalEntry entry) {
        PageRef page = entry.record() instanceof PageChange change ? ref(change.file(), change.block()) : null;
        return new LogLine(entry.lsn(), entry.record().type().name().toLowerCase(), page, entry.lsn() > statementStart);
    }

    private static PageRef ref(String fileName, int page) {
        String table = fileName.endsWith(".tbl") ? fileName.substring(0, fileName.length() - ".tbl".length()) : fileName;
        return new PageRef(table, page);
    }
}
