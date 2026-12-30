package lite.sqlite.cli;

import java.io.BufferedReader;
import java.io.Console;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.Reader;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;

import lite.sqlite.server.queryengine.QueryEngine;

/**
 * Console implementation of the CLI interface.
 * This class provides a command-line interface for interacting with the database.
 */
public class ConsoleCLI implements CLI {
    private final QueryEngine queryEngine;
    private final Reader input;
    private boolean running;
    private TablePrinter tablePrinter;
    
    /**
     * Creates a new ConsoleCLI with the specified query engine, reading standard input.
     * 
     * @param queryEngine the query engine to use
     */
    public ConsoleCLI(QueryEngine queryEngine) {
        this(queryEngine, System.in, systemInputCharset());
    }

    ConsoleCLI(QueryEngine queryEngine, InputStream in, Charset charset) {
        this.queryEngine = queryEngine;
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
                // End of input, also in non-interactive runs: a last statement needs no semicolon.
                SqlInput.split(pending.toString()).forEach(this::execute);
                if (running) {
                    stop();
                }
                return;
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

    /** The next line with its line end, so that text inside a string stays as typed; null at the end. */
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

    private void execute(String sql) {
        if (!running) {
            return; // nothing after exit runs
        }
        if (SqlInput.isExit(sql)) {
            stop();
            return;
        }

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

        System.out.println();
        System.out.print("litesql> ");
    }
}
