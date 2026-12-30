package lite.sqlite.cli.engineview;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

import org.jline.keymap.BindingReader;
import org.jline.keymap.KeyMap;
import org.jline.terminal.Attributes;
import org.jline.terminal.MouseEvent;
import org.jline.terminal.Terminal;
import org.jline.terminal.Terminal.Signal;
import org.jline.utils.InfoCmp.Capability;
import org.jline.utils.NonBlockingReader;

import lite.sqlite.cli.CLI;
import lite.sqlite.cli.engineview.EngineViewScreen.Frame;
import lite.sqlite.cli.engineview.EngineViewScreen.Input;
import lite.sqlite.cli.engineview.EngineViewScreen.ScrollBar;
import lite.sqlite.server.queryengine.QueryEngineImpl;

/** The full-screen shell: a prompt with results on the left, the engine's memory and log on the right. */
public final class EngineViewCLI implements CLI {

    private enum Key { TEXT, ENTER, BACKSPACE, DELETE, LEFT, RIGHT, HOME, END, UP, DOWN, PAGE_UP, PAGE_DOWN, F2, QUIT, CLEAR, PASTE, MOUSE, IGNORE }

    private static final int WHEEL_LINES = 3;
    private static final String PASTE_END = "\033[201~";
    private static final String ENTER_SCREEN = "\033[?1049h\033[?2004h";
    private static final String LEAVE_SCREEN = "\033[?2004l\033[?1049l\033[?25h\033[0m";
    private static final Pattern WARNING = Pattern.compile("(?i)\\bwarn(ing)?\\b|\\bfail(ed|ure)?\\b");
    private static final Pattern STACK_TRACE = Pattern.compile("^(\\s+(at|\\.\\.\\.) |Caused by:|[\\w$.]+(Exception|Error)\\b).*");

    private final Terminal terminal;
    private final QueryEngineImpl engine;
    private final ShellSession session;
    private final EngineViewScreen screen = new EngineViewScreen();
    /** What the terminal displays; null when unknown, which makes the next frame a full one. */
    private Canvas shown;
    private final String database;
    /** Statements offered one after another at an empty prompt; Enter runs the one shown. */
    private final List<String> suggestions;
    private final List<String> history = new ArrayList<>();
    /** What the engine prints while the view is up. */
    private final ByteArrayOutputStream errors = new ByteArrayOutputStream();
    /** Every warning so far, printed again once the screen is left. */
    private final List<String> warnings = new ArrayList<>();
    private final StringBuilder text = new StringBuilder();
    private int cursor;
    private int back;
    private int scroll;
    /** As last drawn; null when there is nothing to scroll. */
    private ScrollBar bar;
    private boolean draggingBar;
    private int nextSuggestion;
    private boolean panel = true;
    private volatile boolean running;
    private long startedAt;

    /** Takes over {@code engine} and {@code terminal}: {@link #stop} closes both. */
    public EngineViewCLI(Terminal terminal, QueryEngineImpl engine, String database, boolean demo) {
        this.terminal = terminal;
        this.engine = engine;
        this.session = new ShellSession(engine);
        this.database = database;
        this.suggestions = demo ? DemoData.STATEMENTS : List.of();
    }

    @Override
    public void start() {
        // The engine prints stack traces for failed statements; on this screen they would land on top of the view.
        PrintStream realErr = System.err;
        System.setErr(new PrintStream(errors, true, StandardCharsets.UTF_8));
        Attributes before = terminal.enterRawMode();
        running = true;
        try {
            terminal.writer().write(ENTER_SCREEN);
            terminal.trackMouse(Terminal.MouseTracking.Button); // presses, drags and the wheel
            terminal.handle(Signal.WINCH, signal -> resized());
            terminal.handle(Signal.INT, signal -> { }); // Ctrl+C must not kill a half-drawn screen; Ctrl+D quits
            BindingReader keys = new BindingReader(terminal.reader());
            KeyMap<Key> map = keyMap();
            splash(keys);
            startedAt = System.nanoTime();
            while (running) {
                draw();
                if (!keyArrives(keys)) {
                    continue; // time to move the cat
                }
                Key key = keys.readBinding(map);
                if (key == null) { // the terminal is gone
                    break;
                }
                synchronized (this) {
                    handle(key, keys);
                }
            }
        } finally {
            running = false;
            terminal.trackMouse(Terminal.MouseTracking.Off);
            terminal.writer().write(LEAVE_SCREEN);
            terminal.flush();
            terminal.setAttributes(before);
            System.setErr(realErr);
            newWarnings(); // any that came after the last statement
            warnings.forEach(realErr::println);
            stop();
        }
    }

    @Override
    public void stop() {
        try {
            terminal.close();
        } catch (IOException e) {
            System.err.println("Could not restore the terminal: " + e.getMessage());
        } finally {
            engine.close();
        }
    }

    private KeyMap<Key> keyMap() {
        KeyMap<Key> map = new KeyMap<>();
        map.setUnicode(Key.TEXT);
        map.setNomatch(Key.IGNORE);
        map.setAmbiguousTimeout(100);
        for (char c = ' '; c < 127; c++) {
            map.bind(Key.TEXT, String.valueOf(c));
        }
        map.bind(Key.ENTER, "\r", "\n");
        map.bind(Key.BACKSPACE, "\b", KeyMap.del());
        map.bind(Key.QUIT, KeyMap.ctrl('D'));
        map.bind(Key.CLEAR, KeyMap.ctrl('C'), KeyMap.ctrl('U'), KeyMap.esc());
        map.bind(Key.PASTE, "\033[200~");
        bind(map, Key.MOUSE, Capability.key_mouse, "\033[M");
        bind(map, Key.UP, Capability.key_up, "\033[A", "\033OA");
        bind(map, Key.DOWN, Capability.key_down, "\033[B", "\033OB");
        bind(map, Key.RIGHT, Capability.key_right, "\033[C", "\033OC");
        bind(map, Key.LEFT, Capability.key_left, "\033[D", "\033OD");
        bind(map, Key.HOME, Capability.key_home, "\033[H", "\033OH", "\033[1~");
        bind(map, Key.END, Capability.key_end, "\033[F", "\033OF", "\033[4~");
        bind(map, Key.DELETE, Capability.key_dc, "\033[3~");
        bind(map, Key.PAGE_UP, Capability.key_ppage, "\033[5~");
        bind(map, Key.PAGE_DOWN, Capability.key_npage, "\033[6~");
        bind(map, Key.F2, Capability.key_f2, "\033OQ", "\033[12~", "\033[[B");
        return map;
    }

    private void bind(KeyMap<Key> map, Key key, Capability capability, String... sequences) {
        String own = KeyMap.key(terminal, capability);
        if (own != null) {
            map.bind(key, own);
        }
        map.bind(key, sequences);
    }

    private void handle(Key key, BindingReader keys) {
        switch (key) {
            case TEXT -> insert(keys.getLastBinding());
            case PASTE -> {
                String pasted = keys.readStringUntil(PASTE_END);
                // Line ends stay: they end "--" comments and may be part of a string.
                insert(pasted == null ? "" : pasted.replaceAll("\\r\\n?", "\n"));
            }
            case ENTER -> submit();
            case BACKSPACE -> {
                if (cursor > 0) {
                    int from = text.offsetByCodePoints(cursor, -1);
                    text.delete(from, cursor);
                    cursor = from;
                }
            }
            case DELETE -> {
                if (cursor < text.length()) {
                    text.delete(cursor, text.offsetByCodePoints(cursor, 1));
                }
            }
            case LEFT -> cursor = cursor == 0 ? 0 : text.offsetByCodePoints(cursor, -1);
            case RIGHT -> cursor = cursor == text.length() ? cursor : text.offsetByCodePoints(cursor, 1);
            case HOME -> cursor = 0;
            case END -> cursor = text.length();
            case UP -> recall(back + 1);
            case DOWN -> recall(back - 1);
            case PAGE_UP -> scroll += Math.max(1, terminal.getHeight() / 2);
            case PAGE_DOWN -> scroll = Math.max(0, scroll - Math.max(1, terminal.getHeight() / 2));
            case MOUSE -> mouse(terminal.readMouseEvent(keys::readCharacter));
            case F2 -> panel = !panel;
            case CLEAR -> setText("");
            case QUIT -> running = false;
            case IGNORE -> { }
        }
    }

    private void mouse(MouseEvent event) {
        switch (event.getType()) {
            case Wheel -> scroll = Math.max(0, scroll + (event.getButton() == MouseEvent.Button.WheelUp ? WHEEL_LINES : -WHEEL_LINES));
            case Pressed -> draggingBar = event.getButton() == MouseEvent.Button.Button1 && bar != null && bar.contains(event.getX(), event.getY());
            case Released -> draggingBar = false;
            default -> { }
        }
        if (draggingBar && bar != null) {
            scroll = bar.scrollAt(event.getY());
        }
    }

    private void insert(String typed) {
        text.insert(cursor, typed);
        cursor += typed.length();
    }

    private void setText(String value) {
        text.setLength(0);
        text.append(value);
        cursor = value.length();
    }

    private void recall(int steps) {
        back = Math.max(0, Math.min(history.size(), steps));
        setText(back == 0 ? "" : history.get(history.size() - back));
    }

    private void submit() {
        String input = text.toString().trim();
        if (input.isEmpty()) {
            if (suggestions.isEmpty()) {
                return;
            }
            input = suggestions.get(nextSuggestion);
            nextSuggestion = (nextSuggestion + 1) % suggestions.size();
        }
        history.add(input);
        back = 0;
        setText("");
        session.run(input);
        newWarnings().forEach(session::warn);
        scroll = screen.scrollToNewest(session, panel, terminal.getWidth(), terminal.getHeight());
        running &= !session.wantsQuit();
    }

    /** Takes what the engine has printed since the last call and keeps the warnings in it. */
    private List<String> newWarnings() {
        String printed;
        synchronized (errors) { // a write between reading and clearing would be lost
            printed = errors.toString(StandardCharsets.UTF_8);
            errors.reset();
        }
        List<String> found = warningLines(printed);
        warnings.addAll(found);
        return found;
    }

    /** The warnings in the engine's error output, without the stack traces of failed statements. */
    static List<String> warningLines(String printed) {
        return printed.lines()
                .filter(line -> WARNING.matcher(line).find() && !STACK_TRACE.matcher(line).matches())
                .toList();
    }

    private long elapsedMillis() {
        return (System.nanoTime() - startedAt) / 1_000_000;
    }

    /** Waits for a key, or while the cat is on screen only until its next step; false if none came. */
    private boolean keyArrives(BindingReader keys) {
        if (!EngineViewScreen.showsCat(terminal.getWidth(), terminal.getHeight())) {
            return true; // reading the key waits for it
        }
        long untilNextStep = EngineViewScreen.STEP_MILLIS - elapsedMillis() % EngineViewScreen.STEP_MILLIS;
        return keys.peekCharacter(untilNextStep) != NonBlockingReader.READ_EXPIRED;
    }

    private synchronized void resized() {
        shown = null; // the terminal moved or dropped cells
        draw();
    }

    private synchronized void draw() {
        int width = terminal.getWidth();
        int height = terminal.getHeight();
        if (!running || width < 20 || height < 8) {
            return;
        }
        String placeholder = suggestions.isEmpty() ? "type SQL, or .help" : suggestions.get(nextSuggestion);
        int step = (int) (elapsedMillis() / EngineViewScreen.STEP_MILLIS);
        Frame frame = screen.draw(session, new Input(text.toString().replace('\n', ' '), cursor, placeholder, scroll, panel, step), database, width, height);
        scroll = Math.min(scroll, frame.maxScroll());
        bar = frame.bar();
        show(frame.canvas());
        terminal.writer().write("\033[" + (frame.cursorY() + 1) + ";" + (frame.cursorX() + 1) + "H\033[?25h");
        terminal.flush();
    }

    private void show(Canvas canvas) {
        // ?2026 asks the terminal to show the frame at once, so redraws do not flicker.
        String changes = canvas.toAnsi(shown);
        if (!changes.isEmpty()) {
            terminal.writer().write("\033[?2026h\033[?25l" + changes + "\033[?2026l");
        }
        shown = canvas;
    }

    /** A cat runs across the screen once; any key skips it. */
    private void splash(BindingReader keys) {
        int width = terminal.getWidth();
        int height = terminal.getHeight();
        if (width < 80 || height < Sprites.RUNNING_CAT_HEIGHT + 2) {
            return;
        }
        int frames = 36;
        for (int i = 0; i <= frames; i++) {
            Canvas canvas = new Canvas(width, height);
            int x = -Sprites.RUNNING_CAT_WIDTH + (width + Sprites.RUNNING_CAT_WIDTH) * i / frames / 2 * 2; // whole pixels
            Sprites.runningCat(canvas, x, (height - Sprites.RUNNING_CAT_HEIGHT) / 2, i);
            show(canvas);
            terminal.flush();
            if (keys.peekCharacter(45) >= 0) {
                return;
            }
        }
    }
}
