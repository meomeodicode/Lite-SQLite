package lite.sqlite.server.queryengine;

import java.util.List;

/**
 * What the engine looks like now and what the last statement did, for display only. A copy: holding
 * it blocks nothing, and changing the engine later does not change it.
 *
 * @param capacity  frames in the buffer pool
 * @param cached    pages in the pool, ordered by table and page
 * @param pagesRead distinct pages the last statement used, whether from memory or from disk
 * @param pagesChanged how many distinct pages the last statement changed
 * @param access    how the last SELECT found its rows; null for any other statement
 * @param log       the newest log records, oldest first
 * @param tables    every table with its columns, ordered by name
 */
public record EngineSnapshot(int capacity, List<CachedPage> cached, List<PageRef> pagesRead, int pagesChanged,
        Access access, List<LogLine> log, List<TableInfo> tables) {

    public record PageRef(String table, int page) {
    }

    /** @param dirty changed in memory and not yet written to the table file */
    public record CachedPage(PageRef ref, boolean dirty) {
    }

    /** @param index the index used, or null when the whole table was read */
    public record Access(String table, String index, int tablePages) {
    }

    /**
     * @param lsn         byte offset just past the record (D-018)
     * @param ref         the changed page; null for a commit
     * @param byLastStatement written by the last statement
     */
    public record LogLine(long lsn, String action, PageRef ref, boolean byLastStatement) {
    }

    public record TableInfo(String name, List<String> columns, List<String> indexes) {
    }
}
