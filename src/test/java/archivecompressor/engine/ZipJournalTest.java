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
        Files.writeString(input.resolve("ДоГоВоР.ZIP"), "existing archive");
        Files.writeString(nested.resolve("Итог.txt"), "report");
        var plan = new ArchivePlanner().analyze(input, output, Parallelism.AUTO);
        var workspace = JobWorkspace.forDestination(output);
        try (var ignored = workspace.lock()) {
            JobJournal.initialize(workspace, plan, CompressionSettings.DEFAULT, Parallelism.AUTO, "test",
                    Map.of("7z", NativeTools.UNAVAILABLE));
            try (var connection = JobJournal.openForExecution(workspace)) {
                var journal = new ZipJournal(connection);
                var first = journal.first("queued", 0).orElseThrow();
                var child = journal.first("queued", first.id()).orElseThrow();
                assertEquals(Path.of("Договор-2.zip"), first.output());
                assertEquals(Path.of("Отчёты", "Итог.zip"), child.output());
                assertEquals(Path.of("Договор.txt"), journal.members(first).getFirst().source().relativePath());
                assertEquals(1, journal.members(first).size());
                assertEquals(1, journal.members(child).size());
                savePublishing(journal, first, Files.writeString(output.resolve(first.output()), "published"));
                Files.createDirectory(output.resolve("Отчёты"));
                Path conflict = Files.writeString(output.resolve(child.output()), "foreign content");
                savePublishing(journal, child, Files.writeString(temporary.resolve("candidate.zip"), "candidate"));
                assertEquals("foreign content", Files.readString(conflict));
            }
        }
        var result = new CopyJob(event -> {}, true).resume(output);

        assertEquals("completed_with_exceptions", result.state());
        assertEquals(1, result.archived());
        assertEquals(1, result.copied());
        assertEquals(1, result.errors());
        assertFalse(Files.exists(output.resolve("Договор.txt")));
        assertEquals("foreign content", Files.readString(output.resolve("Отчёты/Итог.zip")));
        assertEquals("existing archive", Files.readString(output.resolve("ДоГоВоР.ZIP")));
        String report = Files.readString(result.report().orElseThrow());
        assertTrue(report.lines().anyMatch(row -> row.contains("Итог.txt") && row.contains("Выходной файл не создан.")));
        assertFalse(report.lines().anyMatch(row -> row.contains("Договор-2.zip") && row.contains("Выходной файл отсутствует.")));
    }

    @Test
    void plansIndividualZipsExceptForMediaAndCompressedArchives() throws Exception {
        Path input = Files.createDirectory(temporary.resolve("Входная папка"));
        Path output = temporary.resolve("Выход");
        var archiveInputs = java.util.Set.of("план.dwg", "резерв.bak", "настройки.ini", "договор.docx", "без расширения");
        var compressedInputs = java.util.List.of("старый.rar", "копия.7Z", "пакет.zipx", "данные.tar.gz",
                "данные.tgz", "данные.tar.bz2", "данные.txz", "данные.tar.zst", "пакет.cab");
        for (String file : archiveInputs) {
            Files.writeString(input.resolve(file), "content");
        }
        for (String file : compressedInputs) {
            Files.writeString(input.resolve(file), "compressed format classification fixture");
        }
        for (String media : java.util.List.of("фото.jpg", "схема.png", "скан.tiff", "рисунок.webp", "ролик.mp4", "ролик.3gp")) {
            Files.writeString(input.resolve(media), "format classification fixture");
        }
        var plan = new ArchivePlanner().analyze(input, output, Parallelism.AUTO);
        var workspace = JobWorkspace.forDestination(output);
        var planned = new java.util.HashSet<String>();
        try (var ignored = workspace.lock()) {
            JobJournal.initialize(workspace, plan, CompressionSettings.DEFAULT, Parallelism.AUTO, "test",
                    Map.of("7z", NativeTools.UNAVAILABLE));
            try (var connection = JobJournal.openForExecution(workspace)) {
                var journal = new ZipJournal(connection);
                for (var entry = journal.first("queued", 0); entry.isPresent();
                     entry = journal.first("queued", entry.orElseThrow().id())) {
                    var members = journal.members(entry.orElseThrow());
                    assertEquals(1, members.size());
                    planned.add(members.getFirst().source().relativePath().toString());
                }
            }
        }
        assertEquals(archiveInputs, planned);
    }

    private static void savePublishing(ZipJournal journal, ZipJournal.Group group, Path file) throws Exception {
        var member = journal.members(group).getFirst();
        var candidate = CandidateFile.inspect(file);
        journal.beforePublication(group, candidate, Map.of(member.ordinal(), candidate.sha256()));
    }
}
