package lite.sqlite.server.wal;

/** A record as read back from the log, with its LSN: the byte offset just past it (D-018). */
public record WalEntry(long lsn, WalRecord record) {
}
