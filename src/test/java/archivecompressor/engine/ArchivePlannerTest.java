package archivecompressor.engine;

import com.sun.nio.file.ExtendedOpenOption;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.UserDefinedFileAttributeView;
import java.util.List;
import java.util.OptionalInt;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

class ArchivePlannerTest {
    @TempDir
    Path temporary;
    private final ArchivePlanner planner = new ArchivePlanner();

    @Test
    void cancelledAnalysisStopsWithoutCreatingOutput() throws Exception {
        Path source = Files.createDirectory(temporary.resolve("Входные файлы"));
        Files.writeString(source.resolve("файл.txt"), "sample");
        Path output = temporary.resolve("Выходные файлы");
        var checks = new java.util.concurrent.atomic.AtomicInteger();
        assertThrows(java.util.concurrent.CancellationException.class,
                () -> planner.analyze(source, output, Parallelism.AUTO, true, ignored -> {},
                        () -> checks.incrementAndGet() >= 3));
        assertFalse(Files.exists(output));
        assertEquals("sample", Files.readString(source.resolve("файл.txt")));
    }

    @Test
    void excludesHiddenFilesAndEntireHiddenDirectoriesWhenRequested() throws Exception {
        assumeTrue(System.getProperty("os.name").startsWith("Windows"));
        Path source = Files.createDirectory(temporary.resolve("Входная папка"));
        Path hiddenFile = Files.writeString(source.resolve("скрытый.txt"), "hidden");
        Path hiddenDirectory = Files.createDirectory(source.resolve("скрытая папка"));
        Files.writeString(hiddenDirectory.resolve("видимый внутри.txt"), "nested");
        Files.writeString(source.resolve("видимый.txt"), "visible");
        Files.setAttribute(hiddenFile, "dos:hidden", true);
        Files.setAttribute(hiddenDirectory, "dos:hidden", true);

        var excluded = planner.analyze(source, temporary.resolve("Результат 1"), Parallelism.AUTO, false, ignored -> {});
        assertEquals(List.of(Path.of("видимый.txt")), excluded.files().stream().map(ArchivePlan.FileTask::relativePath).toList());
        assertTrue(excluded.directories().isEmpty());
        assertTrue(excluded.issues().isEmpty());
        var included = planner.analyze(source, temporary.resolve("Результат 2"), Parallelism.AUTO, true, ignored -> {});
        assertEquals(3, included.files().size());
        assertTrue(included.directories().contains(Path.of("скрытая папка")));
    }

    @Test
    void plansUnicodeFilesEmptyDirectoriesAndPeakSpaceWithoutCreatingDestination() throws IOException {
        Path source = Files.createDirectory(temporary.resolve("Исходный архив"));
        Path output = temporary.resolve("ещё нет").resolve("Результат");
        Files.createDirectory(source.resolve("Пустая папка"));
        Files.write(source.resolve("Фото.JPG"), new byte[7]);
        Files.write(source.resolve("текст.txt"), new byte[4]);

        ArchivePlan plan = planner.analyze(source, output, new Parallelism(OptionalInt.of(1)));

        assertEquals(List.of(Path.of("Пустая папка")), plan.directories());
        assertEquals(List.of(ArchivePlan.Category.JPEG, ArchivePlan.Category.DOCUMENT),
                plan.files().stream().map(ArchivePlan.FileTask::category).toList());
        assertEquals(plan.files().stream().map(ArchivePlan.FileTask::relativePath).toList(),
                plan.files().stream().map(ArchivePlan.FileTask::outputPath).toList());
        assertEquals(11, plan.sourceBytes());
        assertEquals(7, plan.temporaryBytes());
        assertEquals(18, plan.requiredBytes());
        assertEquals(List.of(), plan.issues());
        assertFalse(Files.exists(output.getParent()));
    }

    @Test
    void refusesMatchingAndNestedRootsInBothDirections() throws IOException {
        Path source = Files.createDirectory(temporary.resolve("source"));

        assertThrows(IOException.class, () -> planner.analyze(source, source, Parallelism.AUTO));
        Path nested = source.resolve("new/output");
        var failure = assertThrows(IOException.class, () -> planner.analyze(source, nested, Parallelism.AUTO));
        assertTrue(failure.getMessage().contains("Выходная папка"));
        assertFalse(Files.exists(nested.getParent()));
        assertThrows(IOException.class, () -> planner.analyze(source, temporary, Parallelism.AUTO));
    }

    @Test
    void reportsJunctionWithoutTraversingItAndResolvesAnAliasedDestination() throws Exception {
        assumeTrue(System.getProperty("os.name").startsWith("Windows"));
        Path source = Files.createDirectory(temporary.resolve("source"));
        Path outside = Files.createDirectory(temporary.resolve("outside"));
        Files.writeString(outside.resolve("outside.txt"), "not part of the archive");
        Path junction = source.resolve("junction");
        Path alias = temporary.resolve("alias");
        createJunction(junction, outside);
        try {
            createJunction(alias, source);
            try {
                ArchivePlan plan = planner.analyze(source, temporary.resolve("result"), Parallelism.AUTO);
                assertTrue(plan.files().isEmpty());
                assertEquals(List.of(new ArchivePlan.Issue(Path.of("junction"), ArchivePlan.Reason.REPARSE_POINT)), plan.issues());
                assertThrows(IOException.class, () -> planner.analyze(source, alias.resolve("nested"), Parallelism.AUTO));
            } finally {
                Files.delete(alias);
            }
        } finally {
            Files.delete(junction);
        }
    }

    @Test
    void includesAFileWithAlternateStreams() throws IOException {
        assumeTrue(System.getProperty("os.name").startsWith("Windows"));
        Path source = Files.createDirectory(temporary.resolve("source"));
        Path file = Files.writeString(source.resolve("file.txt"), "primary");
        assumeTrue(Files.getFileStore(file).supportsFileAttributeView(UserDefinedFileAttributeView.class));
        var attributes = Files.getFileAttributeView(file, UserDefinedFileAttributeView.class);
        attributes.write("extra", ByteBuffer.wrap(new byte[]{1, 2, 3}));

        ArchivePlan plan = planner.analyze(source, temporary.resolve("result"), Parallelism.AUTO);

        assertEquals(1, plan.files().size());
        assertTrue(plan.issues().isEmpty());
    }

    @Test
    void acceptsLongRelativePaths() throws IOException {
        Path source = Files.createDirectory(temporary.resolve("source"));
        Path directory = source;
        for (int i = 0; i < 10; i++) {
            directory = Files.createDirectory(directory.resolve("каталог-длинного-относительного-пути"));
        }
        Path file = Files.writeString(directory.resolve("файл.txt"), "данные");

        ArchivePlan plan = planner.analyze(source, temporary.resolve("result"), Parallelism.AUTO);

        assertEquals(source.relativize(file), plan.files().getFirst().outputPath());
        assertTrue(plan.issues().isEmpty());
    }

    @Test
    void reportsUnreadableFileAndKeepsIndependentEntry() throws IOException {
        assumeTrue(System.getProperty("os.name").startsWith("Windows"));
        Path source = Files.createDirectory(temporary.resolve("source"));
        Path locked = Files.writeString(source.resolve("locked.txt"), "locked");
        Files.writeString(source.resolve("available.txt"), "available");

        try (FileChannel ignored = FileChannel.open(locked, StandardOpenOption.READ, ExtendedOpenOption.NOSHARE_READ)) {
            ArchivePlan plan = planner.analyze(source, temporary.resolve("result"), Parallelism.AUTO);
            assertEquals(Path.of("available.txt"), plan.files().getFirst().relativePath());
            assertEquals(List.of(new ArchivePlan.Issue(Path.of("locked.txt"), ArchivePlan.Reason.UNREADABLE)), plan.issues());
        }
    }

    private static void createJunction(Path link, Path destination) throws Exception {
        Process process = new ProcessBuilder("cmd.exe", "/d", "/c", "mklink", "/J", link.toString(), destination.toString())
                .redirectErrorStream(true).start();
        byte[] response = process.getInputStream().readAllBytes();
        assertEquals(0, process.waitFor(), () -> new String(response));
    }
}
