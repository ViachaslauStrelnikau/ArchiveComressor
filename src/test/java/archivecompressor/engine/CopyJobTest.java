package archivecompressor.engine;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Instant;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

class CopyJobTest {
    @TempDir
    Path temporary;
    private Path input;
    private Path output;
    private final CopyJob engine = new CopyJob();

    @Test
    void retriesTemporaryCopyFailureAndPublishesVerifiedResult() throws Exception {
        var calls = new java.util.concurrent.atomic.AtomicInteger();
        var retrying = new CopyJob((root, file, part) -> {
            if (calls.getAndIncrement() == 0) throw new java.net.SocketTimeoutException("temporary");
            return VerifiedCopy.stage(root, file, part);
        }, path -> Long.MAX_VALUE / 4);
        var settings = new CompressionSettings(CompressionSettings.DEFAULT.jpegQuality(),
                CompressionSettings.VideoQuality.ORIGINAL, false, false, false);

        var result = retrying.start(input, output, settings, Parallelism.AUTO, "test");

        assertEquals(2, calls.get());
        assertEquals(0, result.errors());
        assertEquals(VerifiedCopy.hash(input.resolve("файл.txt")), VerifiedCopy.hash(output.resolve("файл.txt")));
    }

    @Test
    void doesNotRetryPermanentCopyFailure() throws Exception {
        var calls = new java.util.concurrent.atomic.AtomicInteger();
        var retrying = new CopyJob((root, file, part) -> {
            calls.incrementAndGet();
            throw new java.nio.file.AccessDeniedException(file.relativePath().toString());
        }, path -> Long.MAX_VALUE / 4);
        var settings = new CompressionSettings(CompressionSettings.DEFAULT.jpegQuality(),
                CompressionSettings.VideoQuality.ORIGINAL, false, false, false);

        var result = retrying.start(input, output, settings, Parallelism.AUTO, "test");

        assertEquals(1, calls.get());
        assertEquals(1, result.errors());
    }

    @Test
    void reportsTemporaryFailureAfterTenAttempts() throws Exception {
        var calls = new java.util.concurrent.atomic.AtomicInteger();
        var retrying = new CopyJob((root, file, part) -> {
            calls.incrementAndGet();
            throw new java.net.SocketTimeoutException("temporary");
        }, path -> Long.MAX_VALUE / 4, event -> {}, VerifiedCopy::publish, failure -> 0);
        var settings = new CompressionSettings(CompressionSettings.DEFAULT.jpegQuality(),
                CompressionSettings.VideoQuality.ORIGINAL, false, false, false);

        var result = retrying.start(input, output, settings, Parallelism.AUTO, "test");

        assertEquals(10, calls.get());
        assertEquals(1, result.errors());
        assertTrue(Files.readString(result.report().orElseThrow()).contains("network_timeout"));
        assertFalse(Files.exists(output.resolve("файл.txt")));
    }

    @Test
    void stopDuringRetryWaitDoesNotStartAnotherAttempt() throws Exception {
        var calls = new java.util.concurrent.atomic.AtomicInteger();
        var cancellation = new CopyJob.Cancellation();
        var retrying = new CopyJob((root, file, part) -> {
            calls.incrementAndGet();
            throw new java.net.SocketTimeoutException("temporary");
        }, path -> Long.MAX_VALUE / 4, event -> {
            if (event instanceof JobEvent.Progress progress && progress.stage().equals("retry_wait")) cancellation.stop();
        });
        var settings = new CompressionSettings(CompressionSettings.DEFAULT.jpegQuality(),
                CompressionSettings.VideoQuality.ORIGINAL, false, false, false);

        var result = retrying.start(input, output, settings, Parallelism.AUTO, "test", cancellation);

        assertEquals("stopped", result.state());
        assertEquals(1, calls.get());
        assertFalse(Files.exists(output.resolve("файл.txt")));
    }

    @Test
    void pauseDuringRetryWaitLeavesFileAvailableForResume() throws Exception {
        var calls = new java.util.concurrent.atomic.AtomicInteger();
        var pause = new java.util.concurrent.atomic.AtomicReference<java.util.concurrent.CompletableFuture<Void>>();
        var retrying = new CopyJob((root, file, part) -> {
            if (calls.getAndIncrement() == 0) throw new java.net.SocketTimeoutException("temporary");
            return VerifiedCopy.stage(root, file, part);
        }, path -> Long.MAX_VALUE / 4, event -> {
            if (event instanceof JobEvent.Progress progress && progress.stage().equals("retry_wait")) {
                pause.set(java.util.concurrent.CompletableFuture.runAsync(() -> {
                    try { JobControl.pause(output); }
                    catch (Exception ex) { throw new RuntimeException(ex); }
                }));
            }
        });
        var settings = new CompressionSettings(CompressionSettings.DEFAULT.jpegQuality(),
                CompressionSettings.VideoQuality.ORIGINAL, false, false, false);

        var paused = retrying.start(input, output, settings, Parallelism.AUTO, "test");
        pause.get().get(10, java.util.concurrent.TimeUnit.SECONDS);
        assertEquals("paused", paused.state());
        assertEquals(1, calls.get());
        var completed = retrying.resume(output);
        assertEquals(0, completed.errors());
        assertEquals(VerifiedCopy.hash(input.resolve("файл.txt")), VerifiedCopy.hash(output.resolve("файл.txt")));
    }

    @Test
    void processesOtherFilesWhileWaitingToRetry() throws Exception {
        Files.writeString(input.resolve("я.txt"), "other file");
        var calls = new java.util.ArrayList<String>();
        var retrying = new CopyJob((root, file, part) -> {
            calls.add(file.relativePath().toString());
            if (calls.size() == 1) throw new java.net.SocketTimeoutException("temporary");
            return VerifiedCopy.stage(root, file, part);
        }, path -> Long.MAX_VALUE / 4);
        var settings = new CompressionSettings(CompressionSettings.DEFAULT.jpegQuality(),
                CompressionSettings.VideoQuality.ORIGINAL, false, false, false);

        var result = retrying.start(input, output, settings, new Parallelism(java.util.OptionalInt.of(1)), "test");

        assertEquals(0, result.errors());
        assertEquals(List.of("файл.txt", "я.txt", "файл.txt"), calls);
    }

    @Test
    void retriesTemporaryFailureBeforePublication() throws Exception {
        var calls = new java.util.concurrent.atomic.AtomicInteger();
        var retrying = new CopyJob(VerifiedCopy::stage, path -> Long.MAX_VALUE / 4, event -> {}, (part, target, replace) -> {
            if (calls.getAndIncrement() == 0) throw new java.net.SocketTimeoutException("temporary");
            VerifiedCopy.publish(part, target, replace);
        });
        var settings = new CompressionSettings(CompressionSettings.DEFAULT.jpegQuality(),
                CompressionSettings.VideoQuality.ORIGINAL, false, false, false);

        var result = retrying.start(input, output, settings, Parallelism.AUTO, "test");

        assertEquals(2, calls.get());
        assertEquals(0, result.errors());
        assertEquals(VerifiedCopy.hash(input.resolve("файл.txt")), VerifiedCopy.hash(output.resolve("файл.txt")));
    }

    @Test
    void acceptsMatchingPublicationAfterTemporaryMoveError() throws Exception {
        var calls = new java.util.concurrent.atomic.AtomicInteger();
        var retrying = new CopyJob(VerifiedCopy::stage, path -> Long.MAX_VALUE / 4, event -> {}, (part, target, replace) -> {
            calls.incrementAndGet();
            VerifiedCopy.publish(part, target, replace);
            throw new java.net.SocketTimeoutException("outcome uncertain");
        });
        var settings = new CompressionSettings(CompressionSettings.DEFAULT.jpegQuality(),
                CompressionSettings.VideoQuality.ORIGINAL, false, false, false);

        var result = retrying.start(input, output, settings, Parallelism.AUTO, "test");

        assertEquals(1, calls.get());
        assertEquals(0, result.errors());
        assertEquals(VerifiedCopy.hash(input.resolve("файл.txt")), VerifiedCopy.hash(output.resolve("файл.txt")));
    }

    @Test
    void preservesConflictingTargetAfterTemporaryPublicationError() throws Exception {
        var retrying = new CopyJob(VerifiedCopy::stage, path -> Long.MAX_VALUE / 4, event -> {}, (part, target, replace) -> {
            Files.writeString(target, "foreign content");
            throw new java.net.SocketTimeoutException("outcome uncertain");
        });
        var settings = new CompressionSettings(CompressionSettings.DEFAULT.jpegQuality(),
                CompressionSettings.VideoQuality.ORIGINAL, false, false, false);

        var result = retrying.start(input, output, settings, Parallelism.AUTO, "test");

        assertEquals(1, result.errors());
        assertEquals("foreign content", Files.readString(output.resolve("файл.txt")));
    }

    @Test
    void retriesTemporaryZipPublicationFailure() throws Exception {
        checkZipPublicationRetry(false);
    }

    @Test
    void acceptsMatchingZipAfterTemporaryMoveError() throws Exception {
        checkZipPublicationRetry(true);
    }

    private void checkZipPublicationRetry(boolean movedBeforeError) throws Exception {
        Path tools = Path.of("C:/ProgramData/chocolatey/bin");
        assumeTrue(Files.isRegularFile(tools.resolve("7z.exe")));
        assumeTrue(!NativeTools.probe(tools, NativeTools.Tool.SEVEN_ZIP).equals(NativeTools.UNAVAILABLE));
        String oldTools = System.getProperty("archivecompress.tools");
        var calls = new java.util.concurrent.atomic.AtomicInteger();
        try {
            System.setProperty("archivecompress.tools", tools.toString());
            var retrying = new CopyJob(VerifiedCopy::stage, path -> Long.MAX_VALUE / 4, event -> {}, (part, target, replace) -> {
                if (calls.getAndIncrement() == 0) {
                    if (movedBeforeError) VerifiedCopy.publish(part, target, replace);
                    throw new java.net.SocketTimeoutException("temporary");
                }
                VerifiedCopy.publish(part, target, replace);
            });
            var result = retrying.start(input, output, CompressionSettings.DEFAULT, Parallelism.AUTO, "test");
            assertEquals(1, result.archived());
            assertEquals(0, result.errors());
            assertEquals(movedBeforeError ? 1 : 2, calls.get());
            try (var zip = new java.util.zip.ZipFile(output.resolve("файл.zip").toFile(), java.nio.charset.StandardCharsets.UTF_8)) {
                assertEquals("тестовые данные", new String(zip.getInputStream(zip.getEntry("файл.txt")).readAllBytes(), java.nio.charset.StandardCharsets.UTF_8));
            }
        } finally {
            if (oldTools == null) System.clearProperty("archivecompress.tools");
            else System.setProperty("archivecompress.tools", oldTools);
        }
    }

    private void addStreams(Path path) throws Exception {
        var view = Files.getFileAttributeView(path, java.nio.file.attribute.UserDefinedFileAttributeView.class);
        assumeTrue(Files.getFileStore(path).supportsFileAttributeView(java.nio.file.attribute.UserDefinedFileAttributeView.class));
        view.write("Zone.Identifier", java.nio.ByteBuffer.wrap("[ZoneTransfer]\r\nZoneId=3\r\n".getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        view.write("custom", java.nio.ByteBuffer.wrap(new byte[]{1, 2, 0, 3}));
    }

    @Test
    void copiesDocumentAndAllStreamsWithoutCompression() throws Exception {
        Path source = input.resolve("файл.txt");
        addStreams(source);
        String streams = VerifiedCopy.streamHash(source);

        var outcome = engine.start(input, output, CompressionSettings.DEFAULT, Parallelism.AUTO, "test");

        assertEquals(1, outcome.copied());
        assertEquals(0, outcome.errors());
        assertEquals(VerifiedCopy.hash(source), VerifiedCopy.hash(output.resolve("файл.txt")));
        assertEquals(streams, VerifiedCopy.streamHash(output.resolve("файл.txt")));
        assertFalse(Files.exists(output.resolve("файл.zip")));
    }

    @Test
    void copiesDocumentWithStreamsEvenWhenZipToolIsAvailable() throws Exception {
        Path tools = Path.of("C:/ProgramData/chocolatey/bin");
        assumeTrue(Files.isRegularFile(tools.resolve("7z.exe")));
        assumeTrue(!NativeTools.probe(tools, NativeTools.Tool.SEVEN_ZIP).equals(NativeTools.UNAVAILABLE));
        Path source = input.resolve("файл.txt");
        addStreams(source);
        String oldTools = System.getProperty("archivecompress.tools");
        try {
            System.setProperty("archivecompress.tools", tools.toString());
            var outcome = engine.start(input, output, CompressionSettings.DEFAULT, Parallelism.AUTO, "test");
            assertEquals(1, outcome.copied());
            assertEquals(0, outcome.archived());
            assertEquals(VerifiedCopy.streamHash(source), VerifiedCopy.streamHash(output.resolve("файл.txt")));
        } finally {
            if (oldTools == null) System.clearProperty("archivecompress.tools");
            else System.setProperty("archivecompress.tools", oldTools);
        }
    }

    @Test
    void copiesPhotoWithStreamsWithoutCompression() throws Exception {
        Path photo = Files.writeString(input.resolve("фото.jpg"), "not a jpeg");
        addStreams(photo);
        var outcome = engine.start(input, output, CompressionSettings.DEFAULT, Parallelism.AUTO, "test");
        assertEquals(0, outcome.errors());
        assertEquals(VerifiedCopy.hash(photo), VerifiedCopy.hash(output.resolve("фото.jpg")));
        assertEquals(VerifiedCopy.streamHash(photo), VerifiedCopy.streamHash(output.resolve("фото.jpg")));
    }

    @Test
    void recoveryAcceptsPublishedCopyOnlyWhenStreamsMatch() throws Exception {
        Path source = input.resolve("файл.txt");
        addStreams(source);
        var plan = new ArchivePlanner().analyze(input, output, Parallelism.AUTO);
        var workspace = JobWorkspace.forDestination(plan.paths().output());
        try (var ignored = workspace.lock()) {
            JobJournal.initialize(workspace, plan, CompressionSettings.DEFAULT, Parallelism.AUTO, "test", java.util.Map.of(), DestinationMode.EMPTY);
            try (var connection = JobJournal.openForExecution(workspace)) {
                var journal = new JournalTasks(connection);
                var entry = journal.page("queued", 0, 1).getFirst();
                Path published = Files.copy(source, output.resolve("файл.txt"), java.nio.file.StandardCopyOption.COPY_ATTRIBUTES);
                journal.setStreamHash(entry.ordinal(), VerifiedCopy.streamHash(published));
                journal.update(entry, "publishing", VerifiedCopy.hash(published), null);
                journal.state("running");
            }
        }
        var outcome = engine.resume(output);
        assertEquals(1, outcome.copied());
        assertEquals(VerifiedCopy.streamHash(source), VerifiedCopy.streamHash(output.resolve("файл.txt")));
    }

    @Test
    void recoveryReportsConflictWhenPublishedStreamWasChanged() throws Exception {
        Path source = input.resolve("файл.txt");
        addStreams(source);
        var plan = new ArchivePlanner().analyze(input, output, Parallelism.AUTO);
        var workspace = JobWorkspace.forDestination(plan.paths().output());
        try (var ignored = workspace.lock()) {
            JobJournal.initialize(workspace, plan, CompressionSettings.DEFAULT, Parallelism.AUTO, "test", java.util.Map.of(), DestinationMode.EMPTY);
            try (var connection = JobJournal.openForExecution(workspace)) {
                var journal = new JournalTasks(connection);
                var entry = journal.page("queued", 0, 1).getFirst();
                Path published = Files.copy(source, output.resolve("файл.txt"), java.nio.file.StandardCopyOption.COPY_ATTRIBUTES);
                journal.setStreamHash(entry.ordinal(), VerifiedCopy.streamHash(published));
                journal.update(entry, "publishing", VerifiedCopy.hash(published), null);
                Files.getFileAttributeView(published, java.nio.file.attribute.UserDefinedFileAttributeView.class)
                        .write("custom", java.nio.ByteBuffer.wrap(new byte[]{9}));
                journal.state("running");
            }
        }
        var outcome = engine.resume(output);
        assertEquals(1, outcome.errors());
        assertEquals("completed_with_exceptions", outcome.state());
    }

    @Test
    void copiesCurrentPhotoWhenItChangedAfterPlanningAndCannotBeCompressed() throws Exception {
        Path photo = input.resolve("фото.jpg");
        Files.writeString(photo, "old photo");
        var plan = new ArchivePlanner().analyze(input, output, Parallelism.AUTO);
        Files.writeString(photo, "new invalid image content");

        var outcome = engine.start(plan, CompressionSettings.DEFAULT, Parallelism.AUTO, "test", new CopyJob.Cancellation());

        assertEquals(0, outcome.errors());
        assertEquals(VerifiedCopy.hash(photo), VerifiedCopy.hash(output.resolve("фото.jpg")));
    }

    @Test
    void retriesCopyWhenSourceChangesDuringProcessing() throws Exception {
        var plan = new ArchivePlanner().analyze(input, output, Parallelism.AUTO);
        var calls = new java.util.concurrent.atomic.AtomicInteger();
        var retrying = new CopyJob((root, file, part) -> {
            if (calls.getAndIncrement() == 0) Files.writeString(root.resolve(file.relativePath()), "changed contents");
            return VerifiedCopy.stage(root, file, part);
        }, path -> Long.MAX_VALUE / 4);
        var settings = new CompressionSettings(CompressionSettings.DEFAULT.jpegQuality(),
                CompressionSettings.VideoQuality.ORIGINAL, false, false, false);

        var outcome = retrying.start(plan, settings, Parallelism.AUTO, "test", new CopyJob.Cancellation());

        assertEquals(0, outcome.errors());
        assertTrue(calls.get() >= 2);
        assertEquals(VerifiedCopy.hash(input.resolve("файл.txt")), VerifiedCopy.hash(output.resolve("файл.txt")));
    }

    @Test
    void compressesCurrentDocumentWhenItChangedAfterPlanning() throws Exception {
        Path tools = Path.of("C:/ProgramData/chocolatey/bin");
        assumeTrue(Files.isRegularFile(tools.resolve("7z.exe")));
        assumeTrue(!NativeTools.probe(tools, NativeTools.Tool.SEVEN_ZIP).equals(NativeTools.UNAVAILABLE));
        String oldTools = System.getProperty("archivecompress.tools");
        try {
            System.setProperty("archivecompress.tools", tools.toString());
            var plan = new ArchivePlanner().analyze(input, output, Parallelism.AUTO);
            String content = "current document ".repeat(100);
            Files.writeString(input.resolve("файл.txt"), content);
            var outcome = engine.start(plan, CompressionSettings.DEFAULT, Parallelism.AUTO, "test", new CopyJob.Cancellation());
            assertEquals(1, outcome.archived());
            try (var zip = new java.util.zip.ZipFile(output.resolve("файл.zip").toFile(), java.nio.charset.StandardCharsets.UTF_8)) {
                assertEquals(content, new String(zip.getInputStream(zip.getEntry("файл.txt")).readAllBytes(), java.nio.charset.StandardCharsets.UTF_8));
            }
        } finally {
            if (oldTools == null) System.clearProperty("archivecompress.tools");
            else System.setProperty("archivecompress.tools", oldTools);
        }
    }

    @Test
    void reportsFailureWhenSourceKeepsChangingDuringEveryCopyAttempt() throws Exception {
        var plan = new ArchivePlanner().analyze(input, output, Parallelism.AUTO);
        var retrying = new CopyJob((root, file, part) -> {
            Files.writeString(root.resolve(file.relativePath()), "more", java.nio.file.StandardOpenOption.APPEND);
            return VerifiedCopy.stage(root, file, part);
        }, path -> Long.MAX_VALUE / 4);
        var settings = new CompressionSettings(CompressionSettings.DEFAULT.jpegQuality(),
                CompressionSettings.VideoQuality.ORIGINAL, false, false, false);

        var outcome = retrying.start(plan, settings, Parallelism.AUTO, "test", new CopyJob.Cancellation());

        assertEquals(1, outcome.errors());
        assertFalse(Files.exists(output.resolve("файл.txt")));
    }

    @Test
    void copiesEachCategoryWithItsOriginalNameWhenCompressionIsDisabled() throws Exception {
        var filenames = List.of("файл.txt", "Фото 1.jpg", "Фото 2.png", "Видео.mp4");
        for (String filename : filenames.subList(1, filenames.size())) {
            Files.writeString(input.resolve(filename), filename);
        }
        var settings = new CompressionSettings(CompressionSettings.DEFAULT.jpegQuality(),
                CompressionSettings.VideoQuality.ORIGINAL, true, false, false);

        var outcome = engine.start(input, output, settings, Parallelism.AUTO, "test");

        assertEquals(4, outcome.copied());
        assertEquals(0, outcome.optimized());
        assertEquals(0, outcome.archived());
        assertEquals(settings, JobJournal.status(output).compression());
        for (String filename : filenames) {
            assertEquals(VerifiedCopy.hash(input.resolve(filename)), VerifiedCopy.hash(output.resolve(filename)));
        }
        assertFalse(Files.exists(output.resolve("файл.txt.zip")));
    }

    @BeforeEach
    void setUp() throws Exception {
        assumeTrue(System.getProperty("os.name").startsWith("Windows"));
        assumeTrue(Files.getFileStore(temporary).type().equalsIgnoreCase("NTFS"));
        input = Files.createDirectory(temporary.resolve("Входная папка"));
        output = temporary.resolve("Компактная копия");
        Files.writeString(input.resolve("файл.txt"), "тестовые данные");
        Files.createDirectory(input.resolve("пустая папка"));
    }

    @Test
    void verifiesAndPublishesCopyAndPreservesEmptyDirectory() throws Exception {
        String originalHash = VerifiedCopy.hash(input.resolve("файл.txt"));
        var outcome = engine.start(input, output, CompressionSettings.DEFAULT, Parallelism.AUTO, "test");

        assertEquals("completed", outcome.state());
        assertEquals(1, outcome.copied());
        assertEquals(originalHash, VerifiedCopy.hash(output.resolve("файл.txt")));
        assertEquals(originalHash, VerifiedCopy.hash(input.resolve("файл.txt")));
        assertEquals(Files.getLastModifiedTime(input.resolve("файл.txt")), Files.getLastModifiedTime(output.resolve("файл.txt")));
        assertTrue(Files.isDirectory(output.resolve("пустая папка")));
    }

    @Test
    void finalVerificationAcceptsAnEmptyFile() throws Exception {
        Files.writeString(input.resolve("файл.txt"), "");
        var outcome = new CopyJob(event -> {}, true).start(
                input, output, CompressionSettings.DEFAULT, Parallelism.AUTO, "test");

        assertEquals("completed", outcome.state());
        assertEquals(0, Files.size(output.resolve("файл.txt")));
        assertEquals(0, outcome.issues());
    }

    @Test
    void finalVerificationReportsMissingFilesDirectoriesAndChangedSizes() throws Exception {
        Files.writeString(input.resolve("ещё файл.txt"), "данные");
        var verifying = new CopyJob(event -> {
            if (event instanceof JobEvent.Finished finished) {
                try {
                    if (finished.relativePath().equals(Path.of("файл.txt"))) {
                        Files.writeString(output.resolve(finished.relativePath()), "");
                        Files.delete(output.resolve("пустая папка"));
                    } else {
                        Files.delete(output.resolve(finished.relativePath()));
                    }
                } catch (IOException ex) {
                    throw new UncheckedIOException(ex);
                }
            }
        }, true);

        var outcome = verifying.start(input, output, CompressionSettings.DEFAULT, Parallelism.AUTO, "test");

        assertEquals("completed_with_exceptions", outcome.state());
        assertEquals(3, outcome.issues());
        String report = Files.readString(outcome.report().orElseThrow());
        assertTrue(report.contains("Проверка результата"));
        assertTrue(report.lines().anyMatch(row -> row.contains("ещё файл.txt") && row.contains("Выходной файл отсутствует.")));
        assertTrue(report.lines().anyMatch(row -> row.contains("пустая папка") && row.contains("Выходная папка отсутствует.")));
        assertTrue(report.lines().anyMatch(row -> row.contains("\"файл.txt\"") && row.contains("найдено 0")));
    }

    @Test
    void removesCompletedWorkspaceAndRetainsReportAndStatus() throws Exception {
        var workspace = JobWorkspace.forDestination(output);

        var outcome = engine.start(input, output, CompressionSettings.DEFAULT, Parallelism.AUTO, "test");

        assertFalse(Files.exists(workspace.serviceDirectory()));
        assertTrue(Files.readString(outcome.report().orElseThrow()).contains("файл.txt"));
        assertEquals(outcome, JobJournal.status(output));
        assertEquals(new JobControl.Saved(outcome, false), JobControl.find(output).orElseThrow());
        assertEquals(outcome, JobControl.pause(output));
        JobControl.checkNewDestination(output);
        assertTrue(JobControl.destinationHasFiles(output));
        assertEquals(outcome, JobJournal.status(output));
        assertThrows(IOException.class, () -> engine.resume(output));
        assertFalse(Files.exists(workspace.serviceDirectory()));
    }

    @Test
    void checksNewDestinationWithoutCreatingOrReplacingFiles() throws Exception {
        JobControl.checkNewDestination(output);
        assertFalse(Files.exists(output));
        assertFalse(JobControl.destinationHasFiles(output));
        Files.createDirectory(output);
        JobControl.checkNewDestination(output);
        assertFalse(JobControl.destinationHasFiles(output));

        Path existing = Files.writeString(output.resolve("Старый результат.txt"), "сохранённый файл");
        JobControl.checkNewDestination(output);
        assertTrue(JobControl.destinationHasFiles(output));
        assertEquals("сохранённый файл", Files.readString(existing));
    }

    @Test
    void replacesMatchingFilesOnAnotherRunAndKeepsBothReports() throws Exception {
        var first = engine.start(input, output, CompressionSettings.DEFAULT, Parallelism.AUTO, "test");
        Path unrelated = Files.writeString(output.resolve("другой.bin"), "keep");
        Files.writeString(input.resolve("файл.txt"), "second version");

        var second = runWith(DestinationMode.REPLACE_FILES);

        assertEquals("completed", second.state());
        assertEquals("second version", Files.readString(output.resolve("файл.txt")));
        assertEquals("keep", Files.readString(unrelated));
        assertTrue(Files.isRegularFile(first.report().orElseThrow()));
        assertFalse(first.jobId().equals(second.jobId()));
        assertEquals(second, JobJournal.status(output));
        assertFalse(Files.exists(JobWorkspace.forDestination(output).serviceDirectory()));
    }

    @Test
    void clearsTheConfirmedFolderWithoutFollowingJunctions() throws Exception {
        Files.createDirectory(output);
        Path stale = Files.createDirectories(output.resolve("устарело"));
        Files.writeString(stale.resolve("лишний.bin"), "stale");
        Path junction = stale.resolve("junction");
        var command = new ProcessBuilder("cmd.exe", "/d", "/c", "mklink", "/J", junction.toString(), input.toString())
                .redirectErrorStream(true).start();
        command.getInputStream().readAllBytes();
        int exitCode = command.waitFor();
        assertEquals(0, exitCode);
        try {
            assertEquals("completed", runWith(DestinationMode.CLEAR).state());
            assertFalse(Files.exists(stale));
            assertEquals("тестовые данные", Files.readString(input.resolve("файл.txt")));
            assertEquals("тестовые данные", Files.readString(output.resolve("файл.txt")));
        } finally {
            Files.deleteIfExists(junction);
        }
    }

    @Test
    void resumesAuthorizedReplacementAfterInterruptionBeforeRename() throws Exception {
        var first = engine.start(input, output, CompressionSettings.DEFAULT, Parallelism.AUTO, "test");
        Files.writeString(input.resolve("файл.txt"), "updated");
        var workspace = preparePublication(DestinationMode.REPLACE_FILES);
        Path part = Files.createDirectory(workspace.serviceDirectory().resolve("pending")).resolve("1.part");
        Files.copy(input.resolve("файл.txt"), part);
        assertFalse(JobJournal.status(output).jobId().equals(first.jobId()));

        var outcome = engine.resume(output);

        assertEquals("completed", outcome.state());
        assertEquals("updated", Files.readString(output.resolve("файл.txt")));
        assertEquals(outcome, JobJournal.status(output));
    }

    private JobJournal.Snapshot runWith(DestinationMode mode) throws Exception {
        var plan = new ArchivePlanner().analyze(input, output, Parallelism.AUTO);
        return engine.start(plan, CompressionSettings.DEFAULT, Parallelism.AUTO, "test", new CopyJob.Cancellation(), mode);
    }

    @Test
    void publishesToLongLocalPathOnTheSameVolume() throws Exception {
        Path pending = Files.writeString(temporary.resolve("pending.part"), "verified");
        Path parent = Files.createDirectories(temporary.resolve("а".repeat(145)).resolve("б".repeat(108)));
        Path result = parent.resolve("результат.txt");

        VerifiedCopy.publish(pending, result);

        assertEquals("verified", Files.readString(result));
        assertFalse(Files.exists(pending));
    }

    @Test
    void createsAndReopensTheJournalInADeepDestination() throws Exception {
        Path parent = Files.createDirectories(temporary.resolve("папка % # " + "а".repeat(132)).resolve("б".repeat(113)));
        Path destination = parent.resolve("Результат");
        var result = engine.start(input, destination, CompressionSettings.DEFAULT, Parallelism.AUTO, "test");

        assertEquals("completed", result.state());
        assertEquals(result.jobId(), JobJournal.status(destination).jobId());
        assertEquals(VerifiedCopy.hash(input.resolve("файл.txt")), VerifiedCopy.hash(destination.resolve("файл.txt")));
    }

    @Test
    void reportsCopyAndVerificationStagesAndCountsResultBytes() throws Exception {
        Files.delete(input.resolve("файл.txt"));
        Path payload = Files.writeString(input.resolve("проверка.bin"), "payload");
        var events = new java.util.concurrent.CopyOnWriteArrayList<JobEvent>();

        var result = new CopyJob(events::add).start(input, output, CompressionSettings.DEFAULT, Parallelism.AUTO, "test");

        assertEquals(Files.size(payload), result.resultBytes());
        var stages = events.stream().filter(event -> event instanceof JobEvent.Progress)
                .map(event -> (JobEvent.Progress) event).filter(progress -> progress.totalBytes() == result.sourceBytes())
                .map(JobEvent.Progress::stage).distinct().toList();
        assertEquals(java.util.List.of("checking_source", "copying", "checking_result", "rechecking_source"), stages);
    }

    @Test
    void resumesIfProcessStoppedBeforePublication() throws Exception {
        var workspace = preparePublication();
        Path pending = Files.createDirectory(workspace.serviceDirectory().resolve("pending")).resolve("1.part");
        Files.writeString(pending, "stale partial file");

        var outcome = engine.resume(output);

        assertEquals("completed", outcome.state());
        assertEquals(VerifiedCopy.hash(input.resolve("файл.txt")), VerifiedCopy.hash(output.resolve("файл.txt")));
        assertFalse(Files.exists(pending));
    }

    @Test
    void acceptsMatchingPublicationWithoutWritingItAgain() throws Exception {
        preparePublication();
        Path target = Files.copy(input.resolve("файл.txt"), output.resolve("файл.txt"));
        var sentinel = FileTime.from(Instant.parse("2024-01-01T00:00:00Z"));
        Files.setLastModifiedTime(target, sentinel);

        var outcome = engine.resume(output);

        assertEquals("completed", outcome.state());
        assertEquals(1, outcome.copied());
        assertEquals(sentinel, Files.getLastModifiedTime(target));
    }

    @Test
    void recoversPublishedOptimizationAndCountsTheSourceBytesOnce() throws Exception {
        var plan = new ArchivePlanner().analyze(input, output, Parallelism.AUTO);
        var workspace = JobWorkspace.forDestination(plan.paths().output());
        try (var ignored = workspace.lock()) {
            JobJournal.initialize(workspace, plan, CompressionSettings.DEFAULT, Parallelism.AUTO, "test");
            try (var connection = JobJournal.openForExecution(workspace)) {
                var journal = new JournalTasks(connection);
                var entry = journal.page("queued", 0, 1).getFirst();
                Path published = Files.writeString(output.resolve(entry.file().outputPath()), "candidate");
                journal.update(entry, "publishing_image", VerifiedCopy.hash(published), null, Files.size(published));
            }
        }

        var result = engine.resume(output);

        assertEquals("completed", result.state());
        assertEquals(1, result.optimized());
        assertEquals(0, result.copied());
        assertEquals(Files.size(input.resolve("файл.txt")), result.processedBytes());
        assertEquals("candidate", Files.readString(output.resolve("файл.txt")));
    }

    @Test
    void preservesConflictingDestinationAndCopiesOtherFiles() throws Exception {
        Files.writeString(input.resolve("я.txt"), "independent");
        preparePublication();
        Path target = Files.writeString(output.resolve("файл.txt"), "foreign file");

        var outcome = engine.resume(output);

        assertEquals("completed_with_exceptions", outcome.state());
        assertEquals(1, outcome.errors());
        assertEquals(1, outcome.copied());
        assertEquals("foreign file", Files.readString(target));
        assertEquals("independent", Files.readString(output.resolve("я.txt")));
    }

    @Test
    void processesCurrentSourceWhenItChangedSincePlan() throws Exception {
        preparePublication();
        Files.writeString(input.resolve("файл.txt"), "changed");

        var outcome = engine.resume(output);

        assertEquals("completed", outcome.state());
        assertEquals(0, outcome.errors());
        assertEquals("changed", Files.readString(output.resolve("файл.txt")));
    }

    private JobWorkspace preparePublication() throws Exception {
        return preparePublication(DestinationMode.EMPTY);
    }

    private JobWorkspace preparePublication(DestinationMode mode) throws Exception {
        var plan = new ArchivePlanner().analyze(input, output, Parallelism.AUTO);
        var workspace = JobWorkspace.forDestination(plan.paths().output());
        try (var ignored = workspace.lock()) {
            JobJournal.initialize(workspace, plan, CompressionSettings.DEFAULT, Parallelism.AUTO, "test", java.util.Map.of(), mode);
            try (var connection = JobJournal.openForExecution(workspace)) {
                var journal = new JournalTasks(connection);
                var entry = journal.page("queued", 0, 1).getFirst();
                journal.update(entry, "publishing", VerifiedCopy.hash(input.resolve(entry.file().relativePath())), null);
                journal.state("running");
            }
        }
        return workspace;
    }
}
