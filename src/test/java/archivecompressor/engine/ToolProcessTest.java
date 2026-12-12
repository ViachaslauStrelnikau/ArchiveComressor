package archivecompressor.engine;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ToolProcessTest {
    @TempDir
    Path temporary;

    @Test
    void drainsBothPipesAndKeepsBoundedSeparateOutput() throws Exception {
        var result = launch(Duration.ofSeconds(15), "logs", "argument with spaces &");

        assertEquals(7, result.exitCode());
        assertTrue(result.stdout().text().startsWith("argument with spaces & — диагностика"));
        assertTrue(result.stderr().text().startsWith("diagnostic"));
        assertTrue(result.stdout().truncated());
        assertTrue(result.stderr().truncated());
        assertTrue(result.stdout().text().getBytes(java.nio.charset.StandardCharsets.UTF_8).length <= ToolProcess.LOG_LIMIT);
    }

    @Test
    void terminatesProcessOnDeadline() throws Exception {
        Path pidFile = temporary.resolve("process-id.txt");

        assertThrows(IOException.class, () -> launch(Duration.ofSeconds(3), "wait", pidFile.toString()));

        long pid = Long.parseLong(Files.readString(pidFile));
        assertFalse(ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false));
    }

    @Test
    void reportsMissingBinariesWithoutLaunchingAnything() throws Exception {
        var result = NativeTools.inspect(temporary);

        assertEquals(NativeTools.Tool.values().length, result.size());
        assertTrue(result.values().stream().allMatch(NativeTools.UNAVAILABLE::equals));
    }

    private ToolProcess.Result launch(Duration time, String... arguments) throws IOException {
        Path java = ProcessHandle.current().info().command().map(Path::of).orElseThrow();
        var command = new ArrayList<>(List.of("-Dstdout.encoding=UTF-8", "-Dstderr.encoding=UTF-8",
                "-cp", System.getProperty("surefire.test.class.path"), Fixture.class.getName()));
        command.addAll(List.of(arguments));
        return ToolProcess.run(java, command, temporary, time);
    }

    public static final class Fixture {
        public static void main(String[] args) throws Exception {
            if (args[0].equals("wait")) {
                Files.writeString(Path.of(args[1]), Long.toString(ProcessHandle.current().pid()));
                Thread.sleep(Duration.ofSeconds(30));
                return;
            }
            System.out.write((args[1] + " — диагностика").getBytes(java.nio.charset.StandardCharsets.UTF_8));
            System.out.print("o".repeat(ToolProcess.LOG_LIMIT * 3));
            System.err.print("diagnostic");
            System.err.print("e".repeat(ToolProcess.LOG_LIMIT * 3));
            System.exit(7);
        }
    }
}
