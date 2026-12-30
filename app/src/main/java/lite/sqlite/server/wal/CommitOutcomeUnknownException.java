package lite.sqlite.server.wal;

import java.io.IOException;

/**
 * A statement's COMMIT was appended and then the log could not be written or forced. The record may or
 * may not be on disk, and only reading the log again, at the next open, tells which (B32). Every other
 * failure of a statement means it is certainly not stored.
 */
public final class CommitOutcomeUnknownException extends IOException {

    /** In every message, so that a shell can tell this failure from one that changed nothing. */
    public static final String SUMMARY = "the outcome is unknown";

    CommitOutcomeUnknownException(Throwable cause) {
        super("The commit record could not be made durable, so " + SUMMARY + ": the statement may appear after a reopen."
                + " Close and reopen the database and check before retrying"
                + (cause == null ? "" : " (" + cause.getMessage() + ")"), cause);
    }
}
