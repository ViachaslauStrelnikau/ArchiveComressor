package archivecompressor.engine;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

class ZipJournalTest {
    @TempDir
    Path temporary;

    @Test
    void reservesNamesAndRecoversPublishedOrConflictingArchives() throws Exception {
        assumeTrue(System.getProperty("os.name").startsWith("Windows"));
        assumeTrue(Files.getFileStore(temporary).type().equalsIgnoreCase("NTFS"));
        Path input = Files.createDirectory(temporary.resolve("Исходные файлы"));
        Path output = temporary.resolve("Результат");
        Path nested = Files.createDirectory(input.resolve("Отчёты"));
        Files.writeString(input.resolve("Договор.txt"), "contract");
        Files.writeString(input.resolve("_DOCUMENTS.ZIP"), "existing archive");
        Files.writeString(nested.resolve("Итог.txt"), "report");
        var plan = new ArchivePlanner().analyze(input, output, Parallelism.AUTO);
        var workspace = JobWorkspace.forDestination(output);
        try (var ignored = workspace.lock()) {
            JobJournal.initialize(workspace, plan, CompressionSettings.DEFAULT, Parallelism.AUTO, "test",
                    Map.of("7z", NativeTools.UNAVAILABLE));
            try (var connection = JobJournal.openForExecution(workspace)) {
                var journal = new ZipJournal(connection);
                var root = journal.first("queued", 0).orElseThrow();
                var child = journal.first("queued", root.id()).orElseThrow();
                assertEquals(Path.of("_documents-2.zip"), root.output());
                assertEquals(Path.of("Отчёты", "_documents.zip"), child.output());
                assertEquals(1, journal.members(root).size());
                assertEquals(1, journal.members(child).size());
                savePublishing(journal, root, Files.writeString(output.resolve(root.output()), "published"));
                Files.createDirectory(output.resolve("Отчёты"));
                Path conflict = Files.writeString(output.resolve(child.output()), "foreign content");
                savePublishing(journal, child, Files.writeString(temporary.resolve("candidate.zip"), "candidate"));
                assertEquals("foreign content", Files.readString(conflict));
            }
        }
        var result = new CopyJob().resume(output);

        assertEquals("completed_with_exceptions", result.state());
        assertEquals(1, result.archived());
        assertEquals(1, result.copied());
        assertEquals(1, result.errors());
        assertFalse(Files.exists(output.resolve("Договор.txt")));
        assertEquals("foreign content", Files.readString(output.resolve("Отчёты/_documents.zip")));
        assertEquals("existing archive", Files.readString(output.resolve("_DOCUMENTS.ZIP")));
    }

    private static void savePublishing(ZipJournal journal, ZipJournal.Group group, Path file) throws Exception {
        var member = journal.members(group).getFirst();
        var candidate = CandidateFile.inspect(file);
        journal.beforePublication(group, candidate, Map.of(member.ordinal(), candidate.sha256()));
    }
}
