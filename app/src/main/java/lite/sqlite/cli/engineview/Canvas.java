package lite.sqlite.cli.engineview;

import org.jline.utils.WCWidth;

/**
 * A grid of coloured character cells. Drawing outside the grid is ignored, so callers need not clip.
 * A "pixel" is two cells of plain background, about square and free of glyphs: half-block characters
 * would be smaller, but many fonts draw them with gaps or the wrong height.
 */
final class Canvas {
    /** Marks the second cell of a double-width character. */
    private static final int CONTINUED = 0;

    final int width;
    final int height;
    private final int[][] chars;
    private final int[][] fg;
    private final int[][] bg;

    Canvas(int width, int height) {
        this.width = width;
        this.height = height;
        chars = new int[height][width];
        fg = new int[height][width];
        bg = new int[height][width];
        for (int y = 0; y < height; y++) {
            for (int x = 0; x < width; x++) {
                set(x, y, ' ', Palette.INK, Palette.GROUND);
            }
        }
    }

    void set(int x, int y, int codePoint, int foreground, int background) {
        if (x < 0 || y < 0 || x >= width || y >= height) {
            return;
        }
        chars[y][x] = codePoint;
        fg[y][x] = foreground;
        bg[y][x] = background;
    }

    /** Draws {@code text} and returns the column after it. */
    int text(int x, int y, String text, int foreground) {
        return text(x, y, text, foreground, Palette.GROUND);
    }

    int text(int x, int y, String text, int foreground, int background) {
        int column = x;
        for (int cp : printable(text).codePoints().toArray()) {
            int cells = WCWidth.wcwidth(cp);
            if (cells <= 0) {
                continue;
            }
            set(column, y, cp, foreground, background);
            if (cells == 2) {
                set(column + 1, y, CONTINUED, foreground, background);
            }
            column += cells;
        }
        return column;
    }

    /** Fills one cell with {@code colour}. */
    void block(int x, int y, int colour) {
        set(x, y, ' ', colour, colour);
    }

    /** Fills one square pixel, which is the cells {@code x} and {@code x + 1}. */
    void pixel(int x, int y, int colour) {
        block(x, y, colour);
        block(x + 1, y, colour);
    }

    /** Copies {@code rows} rows of {@code source}, from {@code fromRow}, to ({@code x}, {@code y}). */
    void copy(Canvas source, int fromRow, int rows, int x, int y) {
        for (int r = 0; r < rows && fromRow + r < source.height; r++) {
            for (int c = 0; c < source.width; c++) {
                set(x + c, y + r, source.chars[fromRow + r][c], source.fg[fromRow + r][c], source.bg[fromRow + r][c]);
            }
        }
    }

    static int widthOf(String text) {
        return printable(text).codePoints().map(cp -> Math.max(0, WCWidth.wcwidth(cp))).sum();
    }

    /** Shortens {@code text} to {@code max} cells, ending in an ellipsis when something was cut. */
    static String fit(String text, int max) {
        String clean = printable(text);
        if (widthOf(clean) <= max) {
            return clean;
        }
        StringBuilder out = new StringBuilder();
        int used = 0;
        for (int cp : clean.codePoints().toArray()) {
            int cells = Math.max(0, WCWidth.wcwidth(cp));
            if (used + cells > max - 1) {
                break;
            }
            out.appendCodePoint(cp);
            used += cells;
        }
        return max > 0 ? out.append('…').toString() : "";
    }

    /** Stored data must not be able to send control sequences to the terminal. */
    private static String printable(String text) {
        return text.codePoints()
                .map(cp -> Character.isISOControl(cp) ? '·' : cp)
                .collect(StringBuilder::new, StringBuilder::appendCodePoint, StringBuilder::append)
                .toString();
    }

    /** The characters without colours, one line per row, for tests. */
    String plainText() {
        StringBuilder out = new StringBuilder();
        for (int[] row : chars) {
            StringBuilder line = new StringBuilder();
            for (int cp : row) {
                if (cp != CONTINUED) {
                    line.appendCodePoint(cp);
                }
            }
            out.append(line.toString().stripTrailing()).append('\n');
        }
        return out.toString();
    }

    int backgroundAt(int x, int y) {
        return bg[y][x];
    }

    /**
     * Terminal output that turns {@code shown}, what the terminal displays now, into this canvas. Only
     * changed cells are sent, so a keystroke costs a few bytes. Everything is sent when {@code shown} is
     * null or has another size.
     */
    String toAnsi(Canvas shown) {
        boolean all = shown == null || shown.width != width || shown.height != height;
        StringBuilder out = new StringBuilder();
        int lastFg = -1;
        int lastBg = -1;
        for (int y = 0; y < height; y++) {
            int cursor = -1; // the column the terminal cursor is at, when it is on this row
            for (int x = 0; x < width; x++) {
                if (chars[y][x] == CONTINUED) {
                    continue; // drawn with the cell before it
                }
                boolean wide = x + 1 < width && chars[y][x + 1] == CONTINUED;
                if (!all && same(shown, x, y) && (!wide || same(shown, x + 1, y))) {
                    continue;
                }
                if (cursor != x) {
                    out.append("\033[").append(y + 1).append(';').append(x + 1).append('H');
                }
                if (fg[y][x] != lastFg) {
                    lastFg = fg[y][x];
                    colour(out, 38, lastFg);
                }
                if (bg[y][x] != lastBg) {
                    lastBg = bg[y][x];
                    colour(out, 48, lastBg);
                }
                out.appendCodePoint(chars[y][x]);
                cursor = x + (wide ? 2 : 1);
            }
        }
        return out.isEmpty() ? "" : out.append("\033[0m").toString();
    }

    private boolean same(Canvas other, int x, int y) {
        return chars[y][x] == other.chars[y][x] && fg[y][x] == other.fg[y][x] && bg[y][x] == other.bg[y][x];
    }

    private static void colour(StringBuilder out, int kind, int rgb) {
        out.append("\033[").append(kind).append(";2;").append(rgb >> 16 & 255).append(';')
                .append(rgb >> 8 & 255).append(';').append(rgb & 255).append('m');
    }
}
