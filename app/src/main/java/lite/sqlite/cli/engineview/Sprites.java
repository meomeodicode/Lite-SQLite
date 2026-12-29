package lite.sqlite.cli.engineview;

import java.util.Arrays;
import java.util.Map;

/**
 * Pixel art: the wordmark, and a cat from "Cat sprites" by Shepardskin (CC0,
 * https://opengameart.org/content/cat-sprites), mirrored and recoloured to show on a dark ground.
 */
final class Sprites {
    static final int WORDMARK_HEIGHT = 6;
    static final int SMALL_CAT_HEIGHT = 8;
    /** Columns, not pixels, for all widths. */
    static final int WORDMARK_WIDTH = 74;
    static final int SMALL_CAT_WIDTH = 20;
    static final int RUNNING_CAT_WIDTH = 40;
    static final int RUNNING_CAT_HEIGHT = 16;

    /** Fur, shaded fur, inner ear, eye. */
    private static final Map<Character, Integer> CAT_COLOURS =
            Map.of('F', 0xd8cbe6, 'S', 0x9a86ad, 'P', 0xf7a8c4, 'G', 0x2f7d32);

    private static final int PAGE_SPACING = 14;
    private static final int[] PAGE_COLOURS = {0xf7a8c4, 0x8ecbff, 0x9be59b, 0xffe27a};
    /** A database page: a folded corner and two lines of data. */
    private static final String[] PAGE = {
        "###.",
        "#--#",
        "####",
        "#--#",
        "####",
    };

    /** One character per column here. Strokes are two columns wide, which makes their blocks square. */
    private static final String[] WORDMARK = {
        "##.....##..######..#####........######..######...##.....##..######..#####",
        "##.....##....##....##...........##......##..##...##.....##....##....##...",
        "##.....##....##....####...####..######..##..##...##.....##....##....####.",
        "##.....##....##....##...............##..##..##...##.....##....##....##...",
        "#####..##....##....#####........######..#######..#####..##....##....#####",
    };

    /** Half the size of the sprites it is made from, for the header. */
    private static final String[] SMALL_CAT = {
        "F....P...P",
        "F....FGFGF",
        ".F...FFFFF",
        ".FFFFFFFF.",
        "..FFFFFFF.",
        "..FFFFFF..",
        "..FS..FS..",
        "..FS..FS..",
    };

    private static final String[][] SMALL_RUNNING_CAT = {
        {
            "..........",
            ".F.....FF.",
            "F......FGF",
            ".F..FFFFFF",
            "..FFFFFFF.",
            "..FFF..FFF",
            "...F...S..",
            "...F......",
        },
        {
            ".F........",
            "F.........",
            ".F..F..FF.",
            "..FFFFFFGF",
            "..FFFFFFFF",
            ".FF...FFFF",
            "......S..F",
            "..........",
        },
        {
            "..........",
            "FF........",
            "F..FF.....",
            ".FFFFF.FF.",
            "..FFFFFFGF",
            "...FFFFFF.",
            "..FFSSFF..",
            ".....SS.F.",
        },
        {
            "..........",
            ".F........",
            "F......FF.",
            ".FFFFFFFGF",
            "..FFFFFFFF",
            "...FFFFF..",
            "...FFSFF..",
            ".......F..",
        },
        {
            "..........",
            "..........",
            "FF.....FF.",
            "F...FFFFGF",
            ".FFFFFFFFF",
            "...FFFFF..",
            "....FSFF..",
            "....FFF...",
        },
        {
            "..........",
            "..........",
            "FF.....FF.",
            "F...FFFFGF",
            ".FFFFFFFF.",
            "...FFF.FS.",
            "....FS.FF.",
            "....FS....",
        },
    };

    /** One run cycle. */
    private static final String[][] RUNNING_CAT = {
        {
            "....................",
            "....................",
            "..FF................",
            ".F..F.........FFFF..",
            ".F..F..........FFFF.",
            ".FF..........FFFFGFF",
            "..FF.....FFFFFFFFFFF",
            "...FF..FFFFFFFFFFFF.",
            "....FFFFFFFFFFFF....",
            ".....FFFFFFFFFFFFF..",
            ".....FFFFFF..SFFFFF.",
            ".....FFFF.....SS.FF.",
            "......FF......SS....",
            ".....FFS............",
            ".....FFS............",
            "....................",
        },
        {
            "..FF................",
            ".F..F...............",
            ".F..F...............",
            ".FF.................",
            "..FF................",
            "...FF..FFFF...FFFF..",
            "....FFFFFFFFF..FFFF.",
            ".....FFFFFFFFFFFFGFF",
            ".....FFFFFFFFFFFFFFF",
            ".....FFFFFFFFFFFFFF.",
            "...FFFF....FFFFFFF..",
            "...FFF......SSSFFFFF",
            "............SS...FFF",
            ".............SS.....",
            ".............SS.....",
            "....................",
        },
        {
            "....................",
            "....................",
            ".FFF................",
            "F...F...............",
            "FF..................",
            ".FF...FFFF..........",
            "..FFFFFFFFF...FFFF..",
            "....FFFFFFFFF..FFFF.",
            ".....FFFFFFFFFFFFGFF",
            ".....FFFFFFFFFFFFFFF",
            "......FFFFFFFFFFFFF.",
            "......FFFS.FFFFF....",
            ".....FFFS..SSFFF....",
            ".....FFSS..S..FFF...",
            "...........SS..FFF..",
            "...........SS...FF..",
        },
        {
            "....................",
            "....................",
            "....................",
            ".FFF................",
            "F...F...............",
            "FF............FFFF..",
            ".FF....FFFFFF..FFFF.",
            "..FFFFFFFFFFFFFFFGFF",
            "....FFFFFFFFFFFFFFFF",
            "......FFFFFFFFFFFFF.",
            "......FFFFFFFFFFF...",
            "......FFFS..FFFF....",
            "......FFFSS.SFF.....",
            ".......FFSSSSFF.....",
            ".......FF..SS.FF....",
            "..............FF....",
        },
        {
            "....................",
            "....................",
            "....................",
            "....................",
            ".FFF................",
            "F...F.........FFFF..",
            "FF.......FFFF..FFFF.",
            ".FF....FFFFFFFFFFGFF",
            "..FFFFFFFFFFFFFFFFFF",
            "....FFFFFFFFFFFFFFF.",
            "......FFFFFFFFFFF...",
            ".......FFFF.FFFF....",
            ".......FFFS..FFS....",
            "........FFSSFFFS....",
            ".........FFSFFS.....",
            ".........FF.........",
        },
        {
            "....................",
            "....................",
            "....................",
            "....................",
            ".FFF..........FFFF..",
            "F...F..........FFFF.",
            "FF.......FFFFFFFFGFF",
            ".FF....FFFFFFFFFFFFF",
            "..FFFFFFFFFFFFFFFFF.",
            "....FFFFFFFFFFFFF...",
            "......FFFFFF.FFFS...",
            ".......FFFFS..FFFS..",
            ".......FFFS....FFS..",
            "........FFSS...FFS..",
            "........FFSS........",
            "........FF..........",
        },
    };

    private Sprites() {
    }

    /** Stacked blocks with a thin gap under each, and an outline of the same letters one cell down and right. */
    static void wordmark(Canvas canvas, int x, int y) {
        for (int row = 0; row <= WORDMARK.length; row++) {
            for (int column = 0; column < WORDMARK_WIDTH; column++) {
                if (filled(column, row)) {
                    canvas.set(x + column, y + row, '▁', Palette.GROUND, Palette.PINK);
                } else if (shadow(column, row)) {
                    canvas.set(x + column, y + row, line(column, row), Palette.PINK_SHADE, Palette.GROUND);
                }
            }
        }
    }

    private static boolean filled(int column, int row) {
        return row >= 0 && row < WORDMARK.length && column >= 0 && column < WORDMARK[row].length()
                && WORDMARK[row].charAt(column) == '#';
    }

    private static boolean shadow(int column, int row) {
        return filled(column - 1, row - 1) && !filled(column, row);
    }

    /** The line character that joins this shadow cell to its neighbours. */
    private static char line(int column, int row) {
        int joins = (shadow(column, row - 1) ? 1 : 0) + (shadow(column, row + 1) ? 2 : 0)
                + (shadow(column - 1, row) ? 4 : 0) + (shadow(column + 1, row) ? 8 : 0);
        return "─│││─┘┐┤─└┌├─┴┬┼".charAt(joins);
    }

    static void smallCat(Canvas canvas, int x, int y) {
        stamp(canvas, SMALL_CAT, CAT_COLOURS, x, y);
    }

    static void smallRunningCat(Canvas canvas, int x, int y, int frame, boolean toTheLeft) {
        String[] rows = SMALL_RUNNING_CAT[frame % SMALL_RUNNING_CAT.length];
        if (toTheLeft) {
            rows = Arrays.stream(rows).map(row -> new StringBuilder(row).reverse().toString()).toArray(String[]::new);
        }
        stamp(canvas, rows, CAT_COLOURS, x, y);
    }

    /** The cat with its left edge at column {@code x}, and the pages it has shaken loose behind it. */
    static void runningCat(Canvas canvas, int x, int y, int frame) {
        for (int i = 0; i * PAGE_SPACING + PAGE_SPACING <= x; i++) {
            int colour = PAGE_COLOURS[i % PAGE_COLOURS.length];
            int flutter = Math.abs((i * 3 + frame / 2) % 8 - 4);
            stamp(canvas, PAGE, Map.of('#', colour, '-', Palette.SHADE), i * PAGE_SPACING, y + 4 + flutter);
        }
        stamp(canvas, RUNNING_CAT[frame % RUNNING_CAT.length], CAT_COLOURS, x, y);
    }

    private static void stamp(Canvas canvas, String[] rows, Map<Character, Integer> colours, int x, int y) {
        for (int row = 0; row < rows.length; row++) {
            for (int column = 0; column < rows[row].length(); column++) {
                Integer colour = colours.get(rows[row].charAt(column));
                if (colour != null) {
                    canvas.pixel(x + column * 2, y + row, colour);
                }
            }
        }
    }
}
