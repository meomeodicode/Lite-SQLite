package lite.sqlite.cli;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Each runner starts in its own JVM inside a temporary directory, so no real database/ is at risk. */
@DisplayName("Debug runners")
class DebugRunnersTest {

    @TempDir
    Path tempDir;

    private void leavesDatabaseAlone(String mainClass) throws Exception {
        Path database = Files.createDirectory(tempDir.resolve("database"));
        byte[] content = "user data".getBytes(StandardCharsets.UTF_8);
        Files.write(database.resolve("keep.tbl"), content);
        Path temporary = Files.createDirectory(tempDir.resolve("tmp"));
        File log = tempDir.resolve("runner.log").toFile();

        Process process = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-Djava.io.tmpdir=" + temporary, "-cp", System.getProperty("java.class.path"), mainClass)
                .directory(tempDir.toFile()).redirectErrorStream(true).redirectOutput(log).start();
        try {
            assertTrue(process.waitFor(60, TimeUnit.SECONDS), "the runner must finish");
        } finally {
            process.destroyForcibly();
        }
        String output = Files.readString(log.toPath(), StandardCharsets.ISO_8859_1);

        assertEquals(0, process.exitValue(), output);
        assertArrayEquals(new String[] {"keep.tbl"}, database.toFile().list(), output);
        assertArrayEquals(content, Files.readAllBytes(database.resolve("keep.tbl")), output);
        assertTrue(temporary.toFile().list().length > 0, "the runner must work in a new temporary directory\n" + output);
    }

    @Test
    @DisplayName("ManualDebugRunner never touches database/")
    void manualDebugRunner() throws Exception {
        leavesDatabaseAlone("lite.sqlite.cli.ManualDebugRunner");
    }

    @Test
    @DisplayName("TestCLI never touches database/")
    void testCli() throws Exception {
        leavesDatabaseAlone("lite.sqlite.server.demo.TestCLI");
    }
}
