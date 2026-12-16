package archivecompressor.engine;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

class MovOutputsTest {
    @TempDir
    Path temporary;

    @Test
    void recoveryUsesReservedNameAndReportsThePublishedMp4() throws Exception {
        assumeTrue(System.getProperty("os.name").startsWith("Windows"));
        assumeTrue(Files.getFileStore(temporary).type().equalsIgnoreCase("NTFS"));
        Path input = Files.createDirectory(temporary.resolve("Входные файлы"));
        Files.writeString(input.resolve("Clip.mov"), "source");
        Files.writeString(input.resolve("CLIP.MP4"), "original MP4");
        Files.writeString(input.resolve("Other.MOV"), "fallback MOV");
        Path output = Files.createDirectory(temporary.resolve("Результат"));
        Files.writeString(output.resolve("CLIP-MOV.MP4"), "foreign file");
        var plan = new ArchivePlanner().analyze(input, output, Parallelism.AUTO);
        var workspace = JobWorkspace.forDestination(output);
        try (var ignored = workspace.lock()) {
            JobJournal.initialize(workspace, plan, CompressionSettings.DEFAULT, Parallelism.AUTO, "test",
                    Map.of("ffmpeg", NativeTools.UNAVAILABLE), DestinationMode.REPLACE_FILES);
            try (var connection = JobJournal.openForExecution(workspace)) {
                var journal = new JournalTasks(connection);
                var queued = journal.page("queued", 0, 10);
                var clip = queued.stream().filter(task -> task.file().relativePath().equals(Path.of("Clip.mov")))
                        .findFirst().orElseThrow();
                var other = queued.stream().filter(task -> task.file().relativePath().equals(Path.of("Other.MOV")))
                        .findFirst().orElseThrow();
                assertEquals(Path.of("Clip-mov-2.mp4"), clip.movOutput());
                assertEquals(Path.of("Other.mp4"), other.movOutput());
                Path published = Files.writeString(output.resolve(clip.movOutput()), "candidate");
                journal.update(clip, "publishing_image", VerifiedCopy.hash(published), "video_hevc_verified",
                        Files.size(published));
            }
        }

        var result = new CopyJob(event -> {}, true).resume(output);

        assertEquals("completed", result.state());
        assertEquals(1, result.optimized());
        assertEquals(2, result.copied());
        assertEquals("foreign file", Files.readString(output.resolve("CLIP-MOV.MP4")));
        assertEquals("original MP4", Files.readString(output.resolve("CLIP.MP4")));
        assertEquals("fallback MOV", Files.readString(output.resolve("Other.MOV")));
        assertFalse(Files.exists(output.resolve("Other.mp4")));
        assertFalse(Files.exists(output.resolve("Clip.mov")));
        assertTrue(Files.readString(result.report().orElseThrow()).lines()
                .anyMatch(row -> row.startsWith("\"Clip.mov\",\"Clip-mov-2.mp4\"")));
    }
}
