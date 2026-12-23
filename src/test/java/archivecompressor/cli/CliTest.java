package archivecompressor.cli;

import archivecompressor.engine.CompressionSettings;
import archivecompressor.engine.CompressionSettings.VideoQuality;
import archivecompressor.engine.Parallelism;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.OptionalInt;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CliTest {
    private final StringWriter out = new StringWriter();
    private final StringWriter err = new StringWriter();
    private final List<Cli.Request> requests = new ArrayList<>();

    @Test
    void buildsRunRequestWithDefaultsAndPreservesQuotedPaths() {
        assertEquals(0, invoke("run", "--input", "Исходный архив", "--output", "Новая папка"));

        Cli.Request request = requests.getFirst();
        assertEquals(Cli.Command.RUN, request.command());
        assertEquals(Optional.of(Path.of("Исходный архив")), request.input());
        assertEquals(Path.of("Новая папка"), request.output());
        assertEquals(Optional.of(CompressionSettings.DEFAULT), request.compression());
        assertEquals(Optional.of(Parallelism.AUTO), request.jobs());
        assertEquals(Cli.Format.TEXT, request.format());
        assertTrue(request.includeHidden());
        assertFalse(request.verifyOutput());
    }

    @Test
    void acceptsGuiArchiveOptionsForRun() {
        assertEquals(0, invoke("run", "--input", "a", "--output", "b", "--compress-documents", "off",
                "--include-hidden", "off", "--verify-output", "on"));
        var request = requests.getFirst();
        assertFalse(request.compression().orElseThrow().compressDocuments());
        assertFalse(request.includeHidden());
        assertTrue(request.verifyOutput());
    }

    @ParameterizedTest
    @ValueSource(strings = {"--compress-documents", "--include-hidden", "--verify-output"})
    void rejectsInvalidArchiveToggleValues(String flag) {
        assertUsageError("run", "--input", "a", "--output", "b", flag, "invalid");
    }

    @Test
    void acceptsExplicitLosslessVideoPresetJobsAndFormat() {
        assertEquals(0, invoke("analyze", "--input", "a", "--output", "b", "--image-quality", "lossless",
                "--video-quality", "compact", "--jobs", "1", "--format", "jsonl"));

        Cli.Request request = requests.getFirst();
        assertEquals(Optional.of(new CompressionSettings(OptionalInt.empty(), VideoQuality.COMPACT)), request.compression());
        assertEquals(Optional.of(new Parallelism(OptionalInt.of(1))), request.jobs());
        assertEquals(Cli.Format.JSONL, request.format());
    }

    @ParameterizedTest
    @ValueSource(ints = {70, 100})
    void acceptsJpegQualityBoundaries(int quality) {
        assertEquals(0, invoke("analyze", "--input", "a", "--output", "b", "--image-quality", String.valueOf(quality)));
        assertEquals(quality, requests.getFirst().compression().orElseThrow().jpegQuality().orElseThrow());
    }

    @ParameterizedTest
    @ValueSource(strings = {"69", "101", "8.0", "unknown"})
    void rejectsUnsupportedImageQuality(String quality) {
        assertUsageError("run", "--input", "a", "--output", "b", "--image-quality", quality);
    }

    @ParameterizedTest
    @ValueSource(strings = {"0", "-1", "2147483648", "one"})
    void rejectsInvalidJobs(String jobs) {
        assertUsageError("resume", "--output", "b", "--jobs", jobs);
    }

    @Test
    void resumesWithJournalSettingsUnlessJobLimitIsExplicit() {
        assertEquals(0, invoke("resume", "--output", "b"));
        assertEquals(Optional.empty(), requests.getFirst().jobs());
        assertEquals(Optional.empty(), requests.getFirst().compression());

        assertEquals(0, invoke("resume", "--output", "b", "--jobs", "auto", "--verify-output", "on"));
        assertEquals(Optional.of(Parallelism.AUTO), requests.getLast().jobs());
        assertTrue(requests.getLast().verifyOutput());
    }

    @Test
    void rejectsMissingDuplicateUnknownAndInapplicableArguments() {
        assertUsageError("run", "--output", "b");
        assertUsageError("analyze", "--input", "--output", "b");
        assertUsageError("pause", "--output", "a", "--output", "b");
        assertUsageError("status", "--output", "b", "--different");
        assertUsageError("status", "--output", "b", "--input", "a");
        assertUsageError("run", "--input", "a", "--output", "b", "--video-quality", "medium");
        assertUsageError("status", "--output", "b", "--format", "xml");
        assertUsageError("resume", "--output", "b", "--include-hidden", "off");
        assertUsageError("resume", "--output", "b", "--compress-documents", "off");
        assertUsageError("analyze", "--input", "a", "--output", "b", "--verify-output", "on");
    }

    @ParameterizedTest
    @ValueSource(strings = {"analyze", "run", "pause", "resume", "status"})
    void printsCommandHelpWithoutDispatching(String command) {
        assertEquals(0, invoke(command, "--help"));
        assertTrue(out.toString().contains("archive-compress " + command));
        assertTrue(out.toString().contains("--output <путь>"));
        assertTrue(requests.isEmpty());
        assertEquals("", err.toString());
    }

    @Test
    void printsThePackagedVersionWithoutDispatching() {
        assertEquals(0, invoke("--version"));
        assertEquals("archive-compress test-version", out.toString().strip());
        assertTrue(requests.isEmpty());
    }

    private int invoke(String... args) {
        return Cli.run(args, new PrintWriter(out), new PrintWriter(err), "test-version", (request, stdout, stderr) -> {
            requests.add(request);
            return 0;
        });
    }

    private void assertUsageError(String... args) {
        assertEquals(2, invoke(args));
        assertTrue(err.toString().contains("--help"));
        assertEquals("", out.toString());
        assertTrue(requests.isEmpty());
    }
}
