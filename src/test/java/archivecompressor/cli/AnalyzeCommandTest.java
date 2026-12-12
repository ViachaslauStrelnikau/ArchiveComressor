package archivecompressor.cli;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AnalyzeCommandTest {
    @TempDir
    Path temporary;

    @Test
    void writesOnePlanEventToStdoutAndLeavesDestinationUntouched() throws Exception {
        Path source = Files.createDirectory(temporary.resolve("Входная папка"));
        Path output = temporary.resolve("Будущая копия");
        Files.write(source.resolve("план.pdf"), new byte[10]);
        var out = new StringWriter();
        var err = new StringWriter();

        int code = Cli.run(new String[]{"analyze", "--input", source.toString(), "--output", output.toString(),
                        "--format", "jsonl"}, new PrintWriter(out), new PrintWriter(err), "test", AnalyzeCommand::execute);

        assertEquals(0, code);
        assertEquals(1, out.toString().lines().count());
        assertTrue(out.toString().contains("\"event\":\"plan_ready\""));
        assertTrue(out.toString().contains("\"sourceBytes\":10"));
        assertEquals("", err.toString());
        assertFalse(Files.exists(output));
    }

    @Test
    void writesMachineReadableErrorForInvalidRoots() throws Exception {
        Path source = Files.createDirectory(temporary.resolve("input"));
        var out = new StringWriter();
        var err = new StringWriter();

        int code = Cli.run(new String[]{"analyze", "--input", source.toString(), "--output", source.toString(),
                "--format", "json"}, new PrintWriter(out), new PrintWriter(err), "test", AnalyzeCommand::execute);

        assertEquals(4, code);
        assertTrue(out.toString().contains("\"errorCode\":\"path_unavailable\""));
        assertFalse(err.toString().isBlank());
    }
}
