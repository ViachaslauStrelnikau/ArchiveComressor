package archivecompressor.cli;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

class CopyCommandTest {
    @TempDir
    Path temporary;
    private Path input;
    private Path output;
    private final StringWriter out = new StringWriter();
    private final StringWriter err = new StringWriter();

    @BeforeEach
    void setUp() throws Exception {
        assumeTrue(System.getProperty("os.name").startsWith("Windows"));
        assumeTrue(Files.getFileStore(temporary).type().equalsIgnoreCase("NTFS"));
        input = Files.createDirectory(temporary.resolve("Исходные файлы"));
        output = temporary.resolve("Результат");
        Files.writeString(input.resolve("=ячейка, данные.txt"), "данные");
    }

    @Test
    void writesOneJsonSummaryAndExposesSafeCsvWithUnchangedPathsOnDisk() throws Exception {
        assertEquals(0, invoke("run", "--input", input.toString(), "--output", output.toString(), "--format", "json"));
        var lines = out.toString().lines().toList();
        assertEquals(1, lines.size());
        assertTrue(lines.getFirst().contains("\"event\":\"summary\""));
        assertTrue(lines.getFirst().contains("\"copied\":1"));
        assertTrue(lines.getFirst().contains("\"durationMillis\":"));
        assertTrue(lines.getFirst().contains("\"reportPath\":"));
        assertEquals("", err.toString());

        assertTrue(Files.exists(output.resolve("=ячейка, данные.txt")));
        Path report = archivecompressor.engine.JobJournal.status(output).report().orElseThrow();
        List<String> rows = Files.readAllLines(report);
        assertEquals(2, rows.size());
        assertTrue(rows.getFirst().startsWith("\ufeff\"Исходный путь\""));
        assertTrue(rows.getLast().startsWith("\"'=ячейка, данные.txt\",\"'=ячейка, данные.txt\","));
    }

    @Test
    void writesJsonlLifecycleAndKeepsDiagnosticsOutOfStdout() {
        assertEquals(0, invoke("run", "--input", input.toString(), "--output", output.toString(), "--format", "jsonl"));

        List<String> lines = out.toString().lines().toList();
        assertTrue(lines.stream().allMatch(line -> line.startsWith("{") && line.endsWith("}")));
        assertTrue(lines.getFirst().contains("\"event\":\"plan_ready\""));
        assertTrue(lines.get(1).contains("\"event\":\"job_started\""));
        assertTrue(lines.stream().anyMatch(line -> line.contains("\"event\":\"task_progress\"")));
        assertTrue(lines.stream().anyMatch(line -> line.contains("\"stage\":\"checking_source\"")));
        assertTrue(lines.stream().anyMatch(line -> line.contains("\"stage\":\"checking_result\"")));
        assertTrue(lines.stream().anyMatch(line -> line.contains("\"stage\":\"verified\"")));
        assertTrue(lines.get(lines.size() - 2).contains("\"event\":\"task_finished\""));
        assertTrue(lines.getLast().contains("\"event\":\"summary\""));
        assertEquals("", err.toString());
    }

    private int invoke(String... args) {
        return Cli.run(args, new PrintWriter(out), new PrintWriter(err), "test",
                (request, stdout, stderr) -> JobCommands.execute(request, stdout, stderr, "test"));
    }
}
