package lite.sqlite.cli;

import java.io.BufferedReader;
import java.io.Console;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.Reader;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.List;

import lite.sqlite.server.queryengine.QueryEngine;

/**
 * Console implementation of the CLI interface.
 * This class provides a command-line interface for interacting with the database.
 */
public class ConsoleCLI implements CLI {
    private final QueryEngine queryEngine;
    private final Reader input;
    /** Null outside the demo database. */
    private final Lessons lessons;
    private boolean running;
    private TablePrinter tablePrinter;
    
    /**
     * Creates a new ConsoleCLI with the specified query engine, reading standard input.
     * 
     * @param queryEngine the query engine to use
     * @param demo whether the engine holds the sample tables, which the lessons need
     */
    public ConsoleCLI(QueryEngine queryEngine, boolean demo) {
        this(queryEngine, System.in, systemInputCharset(), demo);
    }

    ConsoleCLI(QueryEngine queryEngine, InputStream in, Charset charset) {
        this(queryEngine, in, charset, false);
    }

    private ConsoleCLI(QueryEngine queryEngine, InputStream in, Charset charset, boolean demo) {
        this.queryEngine = queryEngine;
        this.lessons = demo ? new Lessons() : null;
        this.input = new BufferedReader(new InputStreamReader(in, charset));
        this.tablePrinter = new TablePrinter();
    }

    private static Charset systemInputCharset() {
        Console console = System.console(); // null on Java 21 when input or output is redirected
        return inputCharset(System.getProperty("stdin.encoding"), console == null ? null : console.charset());
    }

    /**
     * {@code stdin.encoding} (set by newer JDKs, or with -D) wins, then the console's charset. Without
     * a console the input is a pipe or a file, read as UTF-8 as script files usually are.
     */
    static Charset inputCharset(String stdinEncoding, Charset console) {
        if (stdinEncoding != null && Charset.isSupported(stdinEncoding)) {
            return Charset.forName(stdinEncoding);
        }
        return console != null ? console : StandardCharsets.UTF_8;
    }
    
    @Override
    public void start() {
        running = true;
        
        System.out.println("Welcome to Lite SQLite CLI");
        System.out.println("Enter SQL commands terminated by semicolon (;)");
        System.out.println("Type 'exit;' to quit");
        if (lessons != null) {
            System.out.println("New to databases? Type .learn for lessons, or .next to run the first suggested statement");
        }
        System.out.println();
        
        cliLoop();
    }
    
    @Override
    public void stop() {
        running = false;
        queryEngine.close();
        System.out.println("Goodbye!");
    }
    
    private void cliLoop() {
        StringBuilder pending = new StringBuilder();
        System.out.print("litesql> ");
        while (running) {
            String line = readLine();
            if (line == null) {
                reportUnfinished(pending.toString());
                stop();
                return;
            }
            if (pending.toString().isBlank() && lessonCommand(line.strip())) {
                continue;
            }
            pending.append(line);
            if (line.indexOf(';') < 0) {
                continue;
            }
            int complete = SqlInput.completeLength(pending.toString());
            SqlInput.split(pending.substring(0, complete)).forEach(this::execute);
            pending.delete(0, complete);
        }
    }

    /**
     * The input ended inside a statement. It must not run: a WHERE may be missing, and without it a
     * DELETE or UPDATE changes every row (D-035).
     */
    private static void reportUnfinished(String text) {
        List<String> unfinished = SqlInput.split(text);
        if (!unfinished.isEmpty() && !SqlInput.isExit(unfinished.get(0))) {
            System.err.println("Not run, because it does not end with a semicolon: " + unfinished.get(0));
        }
    }

    /**
     * The next line with its line end, so that text inside a string stays as typed; null at the end
     * of the input, or when it cannot be read any further.
     */
    private String readLine() {
        StringBuilder line = new StringBuilder();
        try {
            for (int c = input.read(); c >= 0; c = input.read()) {
                line.append((char) c);
                if (c == '\n') {
                    break;
                }
            }
        } catch (IOException e) {
            System.err.println("Error: cannot read input: " + e.getMessage());
            return null;
        }
        return line.isEmpty() ? null : line.toString();
    }

    /** Runs {@code .learn} and {@code .next}, which need no semicolon; false for any other line. */
    private boolean lessonCommand(String line) {
        String[] words = line.replaceFirst("\\s*;$", "").split("\\s+", 2);
        if (!words[0].equalsIgnoreCase(".learn") && !words[0].equalsIgnoreCase(".next")) {
            return false;
        }
        if (lessons == null) {
            System.out.println(Lessons.DEMO_ONLY);
        } else if (words[0].equalsIgnoreCase(".next")) {
            runSuggestion();
        } else if (words.length == 1) {
            for (int i = 0; i < Lessons.ALL.size(); i++) {
                System.out.printf("%3d  %s%n", i + 1, Lessons.ALL.get(i).title());
            }
            System.out.println("Type .learn and a number to start one, then .next for each statement.");
        } else if (lessons.start(words[1])) {
            System.out.println(lessons.heading() + ": " + lessons.current().sql());
            System.out.println("Type .next to run it.");
        } else {
            System.out.println("There is no lesson " + words[1] + ". Type .learn for the list.");
        }
        System.out.println();
        System.out.print("litesql> ");
        return true;
    }

    private void runSuggestion() {
        Lessons.Step step = lessons.current();
        if (step == null) {
            System.out.println("That was the last lesson. .learn lists them all.");
            return;
        }
        System.out.println("-- " + lessons.heading());
        lessons.advance();
        for (String sql : SqlInput.split(step.sql())) {
            System.out.println(sql + ";");
            print(sql);
        }
        System.out.println("-- " + step.note());
        if (lessons.current() != null) {
            System.out.println("-- Next: " + lessons.current().sql());
        }
    }

    private void execute(String sql) {
        if (!running) {
            return; // nothing after exit runs
        }
        if (SqlInput.isExit(sql)) {
            stop();
            return;
        }

        print(sql);
        System.out.println();
        System.out.print("litesql> ");
    }

    private void print(String sql) {
        try {
            TableDto result = SqlInput.run(queryEngine, sql);
            if (result.getErrorMessage() == null) {
                tablePrinter.print(result);
            } else {
                System.out.println(result.getErrorMessage());
            }
        } catch (Exception e) {
            System.err.println("Error: " + e.getMessage());
        }
    }
}
