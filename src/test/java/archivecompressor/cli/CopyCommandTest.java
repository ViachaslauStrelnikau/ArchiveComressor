package archivecompressor.cli;

import archivecompressor.engine.JobJournal;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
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

    @Test
    void analyzesAndRunsWithHiddenFilesExcludedAndDocumentsCopied() throws Exception {
        Path hiddenFile = Files.writeString(input.resolve("Скрытый файл.txt"), "скрытый");
        Files.setAttribute(hiddenFile, "dos:hidden", true);
        Path hiddenFolder = Files.createDirectory(input.resolve("Скрытая папка"));
        Files.setAttribute(hiddenFolder, "dos:hidden", true);
        Files.writeString(hiddenFolder.resolve("Документ.txt"), "в скрытой папке");

        assertEquals(0, invoke("analyze", "--input", input.toString(), "--output", output.toString(),
                "--include-hidden", "off", "--compress-documents", "off", "--format", "json"));
        assertTrue(out.toString().contains("\"files\":1"));
        assertFalse(Files.exists(output));

        assertEquals(0, invoke("run", "--input", input.toString(), "--output", output.toString(),
                "--include-hidden", "off", "--compress-documents", "off"));
        var job = JobJournal.status(output);
        assertFalse(job.compression().compressDocuments());
        assertEquals(1, job.copied());
        assertEquals(-1, Files.mismatch(input.resolve("=ячейка, данные.txt"), output.resolve("=ячейка, данные.txt")));
        assertFalse(Files.exists(output.resolve(hiddenFile.getFileName())));
        assertFalse(Files.exists(output.resolve(hiddenFolder.getFileName())));
    }

    @ParameterizedTest
    @ValueSource(strings = {"on", "off"})
    void honorsFinalVerificationWhenAnOutputDisappearsAfterPublication(String verification) throws Exception {
        var stdout = new PrintWriter(out) {
            @Override
            public void println(String line) {
                super.println(line);
                if (line.contains("\"event\":\"task_finished\"")) {
                    try {
                        Files.delete(output.resolve("=ячейка, данные.txt"));
                    } catch (IOException ex) {
                        throw new UncheckedIOException(ex);
                    }
                }
            }
        };
        boolean enabled = verification.equals("on");
        int code = Cli.run(new String[]{"run", "--input", input.toString(), "--output", output.toString(),
                        "--compress-documents", "off", "--verify-output", verification, "--format", "jsonl"},
                stdout, new PrintWriter(err), "test",
                (request, progress, errors) -> JobCommands.execute(request, progress, errors, "test"));

        assertEquals(enabled ? 3 : 0, code);
        Path report = JobJournal.status(output).report().orElseThrow();
        assertEquals(enabled, Files.readString(report).contains("Выходной файл отсутствует."));
    }

    private int invoke(String... args) {
        return Cli.run(args, new PrintWriter(out), new PrintWriter(err), "test",
                (request, stdout, stderr) -> JobCommands.execute(request, stdout, stderr, "test"));
    }
}
