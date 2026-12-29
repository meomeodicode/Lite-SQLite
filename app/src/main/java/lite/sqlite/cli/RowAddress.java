package lite.sqlite.cli;

/** Where a result row is stored: slot {@code slot} of page {@code page} of its table's file. */
public record RowAddress(int page, int slot) {
}
