package lite.sqlite;

import java.io.File;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;

import org.jline.terminal.Terminal;
import org.jline.terminal.TerminalBuilder;

import lite.sqlite.cli.CLI;
import lite.sqlite.cli.ConsoleCLI;
import lite.sqlite.cli.engineview.DemoData;
import lite.sqlite.cli.engineview.EngineViewCLI;
import lite.sqlite.config.AppConfig;
import lite.sqlite.config.EventEmitterFactory;
import lite.sqlite.server.queryengine.QueryEngineImpl;

/**
 * Starts the shell. Options: {@code --demo} opens a new temporary database with sample data;
 * {@code --plain} uses the line-by-line shell, which is also used when there is no real terminal
 * (for example under {@code gradlew runCli}).
 */
public class App {

    public static void main(String[] args) throws IOException {
        AppConfig.initialize();
        List<String> options = Arrays.asList(args);
        boolean demo = options.contains("--demo");
        QueryEngineImpl engine;
        try {
            engine = demo ? openDemo() : new QueryEngineImpl(EventEmitterFactory.create());
        } catch (UncheckedIOException | IllegalStateException e) {
            System.err.println("Cannot open the database. " + e.getMessage());
            System.exit(1);
            return;
        }
        shell(engine, demo, options.contains("--plain")).start();
    }

    private static CLI shell(QueryEngineImpl engine, boolean demo, boolean plain) throws IOException {
        if (!plain) {
            Terminal terminal = TerminalBuilder.builder().system(true).dumb(true).build();
            if (!terminal.getType().startsWith(Terminal.TYPE_DUMB)) {
                return new EngineViewCLI(terminal, engine, demo ? "demo database" : "database/", demo);
            }
            terminal.close();
        }
        return new ConsoleCLI(engine, demo);
    }

    private static QueryEngineImpl openDemo() throws IOException {
        Path directory = Files.createTempDirectory("lite-sqlite-demo");
        File database = new File(directory.toFile(), "database");
        QueryEngineImpl engine = new QueryEngineImpl(database);
        DemoData.load(engine, DemoData.ORDERS, percent -> System.out.print("\rLoading sample data " + percent + "%"));
        System.out.println();
        engine.close(); // writes the pages, so the view starts with none of them marked as changed
        return new QueryEngineImpl(database);
    }
}
