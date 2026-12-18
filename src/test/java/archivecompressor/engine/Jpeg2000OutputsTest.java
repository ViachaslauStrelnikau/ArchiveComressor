package archivecompressor.engine;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

class Jpeg2000OutputsTest {
    @TempDir Path temporary;

    @Test
    void reservesNamesWithoutOverwritingOriginalsAndRecoversPublishedCandidate() throws Exception {
        assumeTrue(System.getProperty("os.name").startsWith("Windows"));
        assumeTrue(Files.getFileStore(temporary).type().equalsIgnoreCase("NTFS"));
        Path input = Files.createDirectory(temporary.resolve("Входные фото"));
        Files.writeString(input.resolve("Clip.jp2"), "source");
        Files.writeString(input.resolve("CLIP.JPG"), "original JPEG");
        Files.writeString(input.resolve("Other.JP2"), "fallback JP2");
        Path output = Files.createDirectory(temporary.resolve("Результат"));
        Files.writeString(output.resolve("CLIP-JP2.JPG"), "foreign JPEG");
        var plan = new ArchivePlanner().analyze(input, output, Parallelism.AUTO);
        var workspace = JobWorkspace.forDestination(output);
        var settings = new CompressionSettings(CompressionSettings.DEFAULT.jpegQuality(),
                CompressionSettings.VideoQuality.ORIGINAL, true, true, false);
        try (var ignored = workspace.lock()) {
            JobJournal.initialize(workspace, plan, settings, Parallelism.AUTO, "test", Map.of(), DestinationMode.REPLACE_FILES);
            try (var connection = JobJournal.openForExecution(workspace)) {
                var journal = new JournalTasks(connection);
                var queued = journal.page("queued", 0, 10);
                var clip = queued.stream().filter(task -> task.file().relativePath().equals(Path.of("Clip.jp2"))).findFirst().orElseThrow();
                var other = queued.stream().filter(task -> task.file().relativePath().equals(Path.of("Other.JP2"))).findFirst().orElseThrow();
                assertEquals(Path.of("Clip-jp2-2.jpg"), clip.movOutput());
                assertEquals(Path.of("Other.jpg"), other.movOutput());
                Path published = Files.writeString(output.resolve(clip.movOutput()), "candidate");
                journal.update(clip, "publishing_image", VerifiedCopy.hash(published), "jp2_jpegli_encoded", Files.size(published));
            }
        }
        var result = new CopyJob(event -> {}, true).resume(output);
        assertEquals("completed", result.state());
        assertEquals("foreign JPEG", Files.readString(output.resolve("CLIP-JP2.JPG")));
        assertEquals("original JPEG", Files.readString(output.resolve("CLIP.JPG")));
        assertEquals("fallback JP2", Files.readString(output.resolve("Other.JP2")));
        assertFalse(Files.exists(output.resolve("Other.jpg")));
        assertTrue(Files.readString(result.report().orElseThrow()).lines()
                .anyMatch(row -> row.startsWith("\"Clip.jp2\",\"Clip-jp2-2.jpg\"")));
    }
}
