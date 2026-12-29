package lite.sqlite.cli.engineview;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import lite.sqlite.cli.RowAddress;
import lite.sqlite.cli.engineview.ShellSession.Entry;
import lite.sqlite.cli.engineview.ShellSession.Tone;
import lite.sqlite.server.queryengine.EngineSnapshot;
import lite.sqlite.server.queryengine.EngineSnapshot.CachedPage;
import lite.sqlite.server.queryengine.EngineSnapshot.LogLine;
import lite.sqlite.server.queryengine.EngineSnapshot.PageRef;
import lite.sqlite.server.queryengine.EngineSnapshot.TableInfo;

/** Draws a {@link ShellSession}. The same state always gives the same canvas; drawn results are kept for the next frame. */
final class EngineViewScreen {

    /**
     * What the user is typing.
     *
     * @param scroll lines up from the newest output
     * @param step how many {@link #STEP_MILLIS} have passed, which decides where the cat is
     */
    record Input(String text, int cursor, String placeholder, int scroll, boolean panel, int step) {
    }

    /**
     * @param cursorX where the terminal cursor belongs, with {@code cursorY}
     * @param bar the scroll bar, or null when all results fit
     */
    record Frame(Canvas canvas, int cursorX, int cursorY, int maxScroll, ScrollBar bar) {
    }

    /** One column beside the results; the thumb's size and place show which part of them is on screen. */
    record ScrollBar(int x, int top, int height, int thumb, int maxScroll) {

        static ScrollBar of(int x, int top, int height, int total) {
            if (height < 2 || total <= height) {
                return null;
            }
            int thumb = Math.max(1, Math.min(height - 1, height * height / total));
            return new ScrollBar(x, top, height, thumb, total - height);
        }

        private void draw(Canvas canvas, int scroll) {
            int thumbTop = top + Math.round((float) (maxScroll - scroll) * (height - thumb) / maxScroll);
            for (int y = top; y < top + height; y++) {
                canvas.block(x, y, y >= thumbTop && y < thumbTop + thumb ? Palette.MUTED : Palette.EMPTY);
            }
        }

        /** Also true one column to each side, since a single column is hard to hit. */
        boolean contains(int column, int row) {
            return Math.abs(column - x) <= 1 && row >= top && row < top + height;
        }

        /** The scroll that centres the thumb on {@code row}. */
        int scrollAt(int row) {
            int above = Math.max(0, Math.min(height - thumb, row - top - thumb / 2));
            return maxScroll - Math.round((float) above * maxScroll / (height - thumb));
        }
    }

    static final int STEP_MILLIS = 90;
    private static final int COLUMNS_PER_STEP = 4;
    private static final int REST_STEPS = 45;

    private static final int MARGIN = 2;
    private static final int WORDMARK_X = MARGIN + Sprites.SMALL_CAT_WIDTH + 3;
    private static final int CELL = 5;
    private static final int PER_ROW = 10;
    private static final int PANEL_WIDTH = CELL * PER_ROW;
    private static final int METER_MAX = 20;
    private static final Pattern TOKEN = Pattern.compile("'[^']*'?|\\w+|[^\\w']");
    private static final Set<String> KEYWORDS = Set.of("select", "from", "where", "insert", "into", "values", "update",
            "set", "delete", "create", "table", "index", "unique", "on", "and", "or", "integer", "varchar");

    /** Results never change, so each is drawn once per width. */
    private final Map<Entry, Canvas> drawnEntries = new IdentityHashMap<>();
    private int drawnWidth;

    private Canvas drawn(Entry entry, int width) {
        if (width != drawnWidth || drawnEntries.size() > 2 * ShellSession.MAX_ENTRIES) {
            drawnEntries.clear();
            drawnWidth = width;
        }
        return drawnEntries.computeIfAbsent(entry, e -> entry(e, width));
    }

    Frame draw(ShellSession session, Input input, String database, int width, int height) {
        Canvas canvas = new Canvas(width, height);
        int top = header(canvas, input.step());
        int promptRow = height - 3;
        boolean panel = input.panel() && width >= PANEL_WIDTH + 60;
        int left = panel ? width - PANEL_WIDTH - 3 * MARGIN - 1 : width - 2 * MARGIN;

        List<Canvas> drawn = session.entries().stream().map(e -> drawn(e, left)).toList();
        int total = drawn.stream().mapToInt(c -> c.height).sum();
        int room = Math.max(0, promptRow - 1 - top);
        int maxScroll = Math.max(0, total - room);
        int scroll = Math.min(input.scroll(), maxScroll);
        int from = Math.max(0, total - room - scroll);
        int row = top + Math.max(0, room - total) - from; // screen row of the first result, maybe above the screen
        for (Canvas c : drawn) {
            int hidden = Math.max(0, top - row);
            int visible = Math.min(c.height, top + room - row) - hidden;
            if (visible > 0) {
                canvas.copy(c, hidden, visible, MARGIN, row + hidden);
            }
            row += c.height;
        }

        ScrollBar bar = ScrollBar.of(MARGIN + left, top, room, total);
        if (bar != null) {
            bar.draw(canvas, scroll);
        }

        for (int x = 0; x < left; x += 2) {
            canvas.set(MARGIN + x, promptRow - 1, '·', Palette.FAINT, Palette.GROUND);
        }
        int cursorX = prompt(canvas, input, promptRow, left);
        footer(canvas, input.panel(), height - 1, scroll > 0, database + " with " + ShellSession.count(session.snapshot().tables().size(), "table"));
        if (panel) {
            int x = MARGIN + left + MARGIN;
            for (int y = top; y < height - 2; y++) {
                canvas.set(x - 1, y, '·', Palette.FAINT, Palette.GROUND);
            }
            panel(canvas, session, x + 1, top, height - 2);
        }
        return new Frame(canvas, cursorX, promptRow, maxScroll, bar);
    }

    /** Scroll that puts the start of the newest entry on screen, for results taller than the screen. */
    int scrollToNewest(ShellSession session, boolean panel, int width, int height) {
        if (session.entries().isEmpty()) {
            return 0;
        }
        int left = panel && width >= PANEL_WIDTH + 60 ? width - PANEL_WIDTH - 3 * MARGIN - 1 : width - 2 * MARGIN;
        int newest = drawn(session.entries().get(session.entries().size() - 1), left).height;
        return Math.max(0, newest - (height - 4 - headerHeight(width, height)));
    }

    private static boolean showsWordmark(int width, int height) {
        return height >= 28 && width >= Sprites.WORDMARK_WIDTH + 2 * MARGIN;
    }

    static boolean showsCat(int width, int height) {
        return showsWordmark(width, height) && width >= WORDMARK_X + Sprites.WORDMARK_WIDTH + MARGIN;
    }

    private static int headerHeight(int width, int height) {
        return showsWordmark(width, height) ? Sprites.SMALL_CAT_HEIGHT + 1 : 2;
    }

    private static int header(Canvas canvas, int step) {
        if (showsCat(canvas.width, canvas.height)) {
            Sprites.wordmark(canvas, WORDMARK_X, 1);
            cat(canvas, step);
        } else if (showsWordmark(canvas.width, canvas.height)) {
            Sprites.wordmark(canvas, MARGIN, 1);
        } else {
            canvas.text(MARGIN, 0, "Lite-SQLite", Palette.PINK);
        }
        return headerHeight(canvas.width, canvas.height);
    }

    /** Runs from its place beside the wordmark across it, back again, then rests before the next lap. */
    private static void cat(Canvas canvas, int step) {
        int farthest = Math.min(canvas.width - MARGIN - Sprites.SMALL_CAT_WIDTH, WORDMARK_X + Sprites.WORDMARK_WIDTH + 2);
        int oneWay = (farthest - MARGIN) / COLUMNS_PER_STEP;
        int now = step % (2 * oneWay + REST_STEPS);
        if (now < oneWay) {
            Sprites.smallRunningCat(canvas, MARGIN + now * COLUMNS_PER_STEP, 0, now, false);
        } else if (now < 2 * oneWay) {
            Sprites.smallRunningCat(canvas, MARGIN + (2 * oneWay - now) * COLUMNS_PER_STEP, 0, now, true);
        } else {
            Sprites.smallCat(canvas, MARGIN, 0);
        }
    }

    private static int prompt(Canvas canvas, Input input, int y, int width) {
        int x = canvas.text(MARGIN, y, "lite", Palette.PINK);
        x = canvas.text(x, y, "► ", Palette.PINK);
        int room = MARGIN + width - x - 1;
        if (input.text().isEmpty()) {
            canvas.text(x, y, Canvas.fit(input.placeholder(), room), Palette.FAINT);
            return x;
        }
        // Keep the cursor visible: drop characters from the left until it fits.
        int start = 0;
        while (Canvas.widthOf(input.text().substring(start, input.cursor())) >= room) {
            start++;
        }
        String visible = input.text().substring(start);
        sql(canvas, x, y, visible, room, 1);
        return x + Canvas.widthOf(input.text().substring(start, input.cursor()));
    }

    private static void footer(Canvas canvas, boolean panel, int y, boolean scrolled, String status) {
        int x = MARGIN;
        String[][] keys = {{"Enter", "run"}, {"Up", "history"}, {"PgUp", scrolled ? "scrolled" : "scroll"},
            {"F2", panel ? "hide engine" : "show engine"}, {"Ctrl+D", "quit"}};
        for (String[] key : keys) {
            x = canvas.text(x, y, " " + key[0] + " ", Palette.GROUND, Palette.MUTED);
            x = canvas.text(x + 1, y, key[1], Palette.MUTED) + 3;
        }
        int right = canvas.width - MARGIN - Canvas.widthOf(status);
        if (right > x) {
            canvas.text(right, y, status, Palette.MUTED);
        }
    }

    // ---- results ----

    private static Canvas entry(Entry entry, int width) {
        Canvas scratch = new Canvas(width, 12 + entry.rows().size() + (entry.sql().length() + entry.note().length()) / Math.max(1, width - 6));
        scratch.text(0, 0, "lite► ", Palette.MUTED);
        int y = sql(scratch, 6, 0, entry.sql(), width - 6, Integer.MAX_VALUE);
        if (!entry.rows().isEmpty()) {
            y = table(scratch, entry, y);
        }
        int colour = switch (entry.tone()) {
            case GOOD -> Palette.GREEN;
            case BAD -> Palette.ERROR;
            case NORMAL -> Palette.MUTED;
        };
        int x = 0;
        for (String line : wrap(entry.note(), width)) {
            x = scratch.text(0, y++, line, colour);
        }
        if (entry.pagesRead() >= 0) {
            meter(scratch, x + 2, y - 1, entry.pagesRead(), entry.tablePages());
        }
        Canvas exact = new Canvas(width, y + 1);
        exact.copy(scratch, 0, y, 0, 0);
        return exact;
    }

    /** One block per page of the table, lit when the statement read it; scaled down for big tables. */
    private static void meter(Canvas canvas, int x, int y, int read, int total) {
        int blocks = Math.min(total, METER_MAX);
        int lit = total == 0 ? 0 : (int) Math.ceil((double) read * blocks / total);
        for (int i = 0; i < blocks; i++) {
            canvas.block(x + i, y, i < lit ? Palette.BLUE : Palette.SHADE);
        }
        canvas.text(x + blocks + 1, y, "read " + read + " of " + ShellSession.count(total, "page"), Palette.MUTED);
    }

    /** Draws highlighted SQL, wrapped at {@code width} for at most {@code maxRows}; returns the row after it. */
    private static int sql(Canvas canvas, int x, int y, String text, int width, int maxRows) {
        int column = 0;
        int row = 0;
        Matcher token = TOKEN.matcher(text);
        while (token.find()) {
            String t = token.group();
            int colour = t.startsWith("'") ? Palette.GREEN
                    : t.matches("\\d+") ? Palette.BLUE
                    : KEYWORDS.contains(t.toLowerCase()) ? Palette.PINK : Palette.INK;
            for (int cp : t.codePoints().toArray()) {
                String c = Character.toString(cp);
                int cells = Canvas.widthOf(c);
                if (column + cells > width) {
                    column = 0;
                    row++;
                }
                if (row >= maxRows) {
                    return y + row;
                }
                canvas.text(x + column, y + row, c, colour);
                column += cells;
            }
        }
        return y + row + 1;
    }

    private static int table(Canvas canvas, Entry entry, int y) {
        List<String> header = new ArrayList<>(entry.columns());
        List<List<String>> rows = new ArrayList<>(entry.rows());
        boolean addressed = entry.addresses() != null;
        if (addressed) {
            header.add(0, "page:slot");
            for (int i = 0; i < rows.size(); i++) {
                RowAddress at = entry.addresses().get(i);
                List<String> row = new ArrayList<>(rows.get(i));
                row.add(0, at.page() + ":" + String.format("%02d", at.slot()));
                rows.set(i, row);
            }
        }
        int[] widths = columnWidths(header, rows, canvas.width - 3);
        int inner = Arrays.stream(widths).map(w -> w + 3).sum() - 1;

        // A chunky frame of solid cells: the header bar on top, a block down each side, a shadow below and right.
        for (int r = -1; r < rows.size(); r++) {
            List<String> cells = r < 0 ? header : rows.get(r);
            int background = r < 0 ? Palette.MUTED : Palette.GROUND;
            canvas.block(0, y, Palette.MUTED);
            int x = 1;
            for (int c = 0; c < widths.length; c++) {
                for (int i = 0; i < widths[c] + 2; i++) {
                    canvas.block(x + i, y, background);
                }
                int colour = r < 0 ? Palette.GROUND : addressed && c == 0 ? Palette.FAINT : Palette.INK;
                canvas.text(x + 1, y, Canvas.fit(cells.get(c), widths[c]), colour, background);
                x += widths[c] + 2;
                if (c < widths.length - 1) {
                    canvas.set(x++, y, r < 0 ? ' ' : '·', Palette.FAINT, background);
                }
            }
            canvas.block(x, y, Palette.MUTED);
            if (r >= 0) {
                canvas.block(x + 1, y, Palette.SHADE);
            }
            y++;
        }
        for (int x = 1; x <= inner + 2; x++) {
            canvas.block(x, y, Palette.SHADE);
        }
        return y + 1;
    }

    private static int[] columnWidths(List<String> header, List<List<String>> rows, int available) {
        int[] widths = new int[header.size()];
        for (int c = 0; c < widths.length; c++) {
            widths[c] = Canvas.widthOf(header.get(c));
            for (List<String> row : rows) {
                widths[c] = Math.max(widths[c], Canvas.widthOf(row.get(c)));
            }
        }
        while (Arrays.stream(widths).map(w -> w + 3).sum() > available) {
            int widest = 0;
            for (int c = 1; c < widths.length; c++) {
                widest = widths[c] > widths[widest] ? c : widest;
            }
            if (widths[widest] <= 3) {
                break; // too many columns to fit: the canvas clips the rest
            }
            widths[widest]--;
        }
        return widths;
    }

    // ---- engine panel ----

    private static void panel(Canvas canvas, ShellSession session, int x, int top, int bottom) {
        EngineSnapshot snapshot = session.snapshot();
        Map<String, String> letters = letters(snapshot);
        int y = heading(canvas, x, top, "Pages in memory", snapshot.cached().size() + " of " + snapshot.capacity() + " frames");
        for (int i = 0; i < snapshot.capacity(); i++) {
            CachedPage page = i < snapshot.cached().size() ? snapshot.cached().get(i) : null;
            frame(canvas, x + i % PER_ROW * CELL, y + i / PER_ROW, page, snapshot, letters);
        }
        y += (snapshot.capacity() + PER_ROW - 1) / PER_ROW;
        int k = canvas.text(x, y, "  ", Palette.BLUE, Palette.BLUE);
        k = canvas.text(k, y, " just used  ", Palette.MUTED);
        k = canvas.text(k, y, "  ", Palette.PINK, Palette.PINK);
        k = canvas.text(k, y, " changed*  ", Palette.MUTED);
        StringBuilder names = new StringBuilder();
        letters.forEach((table, letter) -> names.append(letter).append(' ').append(table).append("  "));
        canvas.text(k, y, Canvas.fit(names.toString().trim(), x + PANEL_WIDTH - 1 - k), Palette.MUTED);

        y = heading(canvas, x, y + 2, "How it ran", "");
        List<String> how = wrap(session.how(), PANEL_WIDTH - 1);
        for (int i = 0; i < 3; i++, y++) {
            canvas.text(x, y, i < how.size() ? how.get(i) : "", Palette.INK);
        }

        y = heading(canvas, x, y + 1, "Write-ahead log", "");
        int room = Math.max(0, Math.min(bottom - y, 10));
        List<LogLine> log = snapshot.log().subList(Math.max(0, snapshot.log().size() - room), snapshot.log().size());
        if (log.isEmpty()) {
            canvas.text(x, y, "No records yet. A write adds the first one.", Palette.MUTED);
        }
        for (LogLine line : log) {
            String what = line.ref() == null ? line.action() : line.action() + " " + line.ref().table() + " page " + line.ref().page();
            canvas.text(x, y++, Canvas.fit(String.format("0x%06X  %s", line.lsn(), what), PANEL_WIDTH - 1),
                    line.byLastStatement() ? Palette.PINK : Palette.MUTED);
        }
    }

    private static int heading(Canvas canvas, int x, int y, String title, String right) {
        canvas.pixel(x, y, Palette.PINK);
        int from = canvas.text(x + 3, y, title, Palette.INK) + 1;
        int to = x + PANEL_WIDTH - 1 - (right.isEmpty() ? 0 : right.length() + 1);
        for (int i = from; i < to; i++) {
            canvas.set(i, y, '·', Palette.FAINT, Palette.GROUND);
        }
        canvas.text(to + 1, y, right, Palette.MUTED);
        return y + 1;
    }

    private static void frame(Canvas canvas, int x, int y, CachedPage page, EngineSnapshot snapshot, Map<String, String> letters) {
        if (page == null) {
            canvas.text(x, y, "    ", Palette.EMPTY, Palette.EMPTY);
            return;
        }
        boolean used = snapshot.pagesRead().contains(page.ref());
        String label = letters.get(page.ref().table()) + page.ref().page() + (page.dirty() ? "*" : "");
        if (label.length() > CELL - 1) {
            label = label.substring(0, CELL - 1);
        }
        int background = page.dirty() ? Palette.PINK : used ? Palette.BLUE : Palette.SHADE;
        String centred = " ".repeat((CELL - 1 - label.length()) / 2) + label;
        canvas.text(x, y, String.format("%-" + (CELL - 1) + "s", centred),
                page.dirty() || used ? Palette.GROUND : Palette.INK, background);
        if (page.dirty() && used) { // both at once: a blue edge on the pink cell
            canvas.set(x + CELL - 2, y, label.length() < CELL - 1 ? ' ' : label.charAt(CELL - 2), Palette.GROUND, Palette.BLUE);
        }
    }

    /** A short name for each table: its first letter that no earlier table took, else a number. */
    private static Map<String, String> letters(EngineSnapshot snapshot) {
        Set<String> tables = new TreeSet<>(snapshot.tables().stream().map(TableInfo::name).toList());
        snapshot.cached().stream().map(CachedPage::ref).map(PageRef::table).forEach(tables::add);
        Map<String, String> letters = new LinkedHashMap<>();
        for (String table : tables) {
            String letter = table.toLowerCase().chars().filter(Character::isLetter).mapToObj(Character::toString)
                    .filter(c -> !letters.containsValue(c)).findFirst().orElse("?");
            letters.put(table, letter);
        }
        return letters;
    }

    static List<String> wrap(String text, int width) {
        List<String> lines = new ArrayList<>();
        StringBuilder line = new StringBuilder();
        for (String word : text.split("\\s+")) {
            String rest = word;
            if (line.length() > 0 && Canvas.widthOf(line + " " + rest) > width) {
                lines.add(line.toString());
                line.setLength(0);
            }
            while (rest.length() > width && line.length() == 0) {
                lines.add(rest.substring(0, width));
                rest = rest.substring(width);
            }
            line.append(line.length() == 0 ? "" : " ").append(rest);
        }
        lines.add(line.toString());
        return lines;
    }
}
