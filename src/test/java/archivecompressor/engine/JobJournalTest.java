package archivecompressor.engine;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.util.OptionalInt;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class JobJournalTest {
    @TempDir
    Path temporary;

    @Test
    void reportDetailsShowsPublishedAndFailedPaths() throws Exception {
        Path output = temporary.resolve("Результат");
        var workspace = JobWorkspace.forDestination(output);
        start(sample(output), CompressionSettings.DEFAULT, Parallelism.AUTO, "test");
        try (var connection = JobJournal.openForExecution(workspace);
             var statement = connection.createStatement()) {
            statement.execute("UPDATE task SET state = 'copied'");
            JobReport.write(workspace, connection, "test");
        }
        var snapshot = JobJournal.read(workspace);
        var copied = ReportDetails.read(snapshot).entries().getFirst();
        assertEquals(snapshot.input().resolve("отчёт.txt").toString(), copied.source());
        assertEquals(snapshot.output().resolve("отчёт.txt").toString(), copied.destination());
        assertEquals("Скопирован без сжатия", copied.action());

        try (var connection = JobJournal.openForExecution(workspace);
             var statement = connection.createStatement()) {
            statement.execute("UPDATE task SET state = 'failed', error_code = 'read_error'");
        }
        var failed = ReportDetails.read(snapshot).entries().getFirst();
        assertEquals("", failed.destination());
        assertTrue(failed.action().contains("Не удалось прочитать"));
    }

    @Test
    void completionSummaryCountsCategoriesAndReportsFailures() throws Exception {
        Path output = temporary.resolve("Результат");
        var plan = sample(output);
        var workspace = JobWorkspace.forDestination(output);
        start(plan, CompressionSettings.DEFAULT, Parallelism.AUTO, "test");
        try (var connection = JobJournal.openForExecution(workspace);
             var statement = connection.createStatement()) {
            statement.execute("UPDATE task SET state = 'failed', error_code = 'read_error'");
            statement.execute("INSERT INTO verification_issue VALUES ('directory', 1, 'empty', 'Папка отсутствует')");
            JobReport.write(workspace, connection, "test");
        }
        var summary = CompletionSummary.read(JobJournal.read(workspace));
        assertEquals(new CompletionSummary.Counts(0, 0, 1), summary.counts().get(CompletionSummary.Kind.DOCUMENTS));
        assertFalse(summary.counts().containsKey(CompletionSummary.Kind.PHOTOS));
        assertFalse(summary.counts().containsKey(CompletionSummary.Kind.VIDEOS));
        assertTrue(summary.issues().stream().anyMatch(issue -> issue.contains("Не удалось прочитать файл")));
        assertTrue(summary.issues().stream().anyMatch(issue -> issue.contains("Папка отсутствует")));
    }

    @Test
    void completionSummarySeparatesCopiedAndCompressedFiles() throws Exception {
        Path output = temporary.resolve("Результат");
        var workspace = JobWorkspace.forDestination(output);
        start(sample(output), CompressionSettings.DEFAULT, Parallelism.AUTO, "test");
        try (var connection = JobJournal.openForExecution(workspace);
             var statement = connection.createStatement()) {
            statement.execute("UPDATE task SET state = 'copied'");
            JobReport.write(workspace, connection, "test");
            var copied = CompletionSummary.read(JobJournal.read(workspace));
            assertEquals(new CompletionSummary.Counts(0, 1, 0), copied.counts().get(CompletionSummary.Kind.DOCUMENTS));

            statement.execute("UPDATE task SET state = 'archived'");
            JobReport.write(workspace, connection, "test");
            var compressed = CompletionSummary.read(JobJournal.read(workspace));
            assertEquals(new CompletionSummary.Counts(1, 0, 0), compressed.counts().get(CompletionSummary.Kind.DOCUMENTS));
        }
    }

    @Test
    void explainsAlternateStreamsWithoutTechnicalCodes() {
        String message = CompletionSummary.issueMessage("ALTERNATE_STREAM");
        assertTrue(message.contains("Файл пропущен"));
        assertFalse(message.contains("ALTERNATE_STREAM"));
        assertFalse(CompletionSummary.failureMessage("unrecognized_code").contains("unrecognized_code"));
    }

    @Test
    void largeFileWarningStartsAbove700MillionBytes() {
        assertFalse(OutputVerification.isLarge(700_000_000L));
        assertTrue(OutputVerification.isLarge(700_000_001L));
    }

    @Test
    void preservesTheVideoProfileVersionWhenReadingAnOlderJob() throws Exception {
        Path output = temporary.resolve("Результат");
        var workspace = JobWorkspace.forDestination(output);
        assertEquals(4, start(sample(output), CompressionSettings.DEFAULT, Parallelism.AUTO, "test").profileVersion());
        try (var connection = JobJournal.connect(workspace.journal(), false);
             var statement = connection.createStatement()) {
            statement.execute("UPDATE job SET profile_version = 1");
        }
        assertEquals(1, JobJournal.status(output).profileVersion());
    }

    @Test
    void resumesWithTheSavedFastVideoMode() throws Exception {
        Path output = temporary.resolve("Компактный архив");
        var settings = new CompressionSettings(OptionalInt.of(80), CompressionSettings.VideoQuality.FAST,
                true, true, false);
        start(sample(output), settings, Parallelism.AUTO, "test");

        var resumed = new CopyJob().resume(output, java.util.Optional.empty(), new CopyJob.Cancellation());

        assertEquals("completed", resumed.state());
        assertEquals(CompressionSettings.VideoQuality.FAST, resumed.compression().videoQuality());
    }

    @Test
    void persistsPlanSettingsAndPathsAcrossConnections() throws Exception {
        Path output = temporary.resolve("Компактный архив");
        var plan = sample(output);
        var jpeg = new CompressionSettings(OptionalInt.of(82), CompressionSettings.VideoQuality.ORIGINAL, false, false, false);
        var jobs = new Parallelism(OptionalInt.of(1));

        var created = start(plan, jpeg, jobs, "test-version");
        assertEquals(created, JobJournal.status(output));
        assertEquals(jpeg, created.compression());
        assertEquals(jobs, created.jobs());
        assertEquals(1, created.files());
        assertEquals(5, created.sourceBytes());
        assertEquals("planned", created.state());
        assertEquals("test-version", created.engineVersion());

        try (var connection = JobJournal.connect(JobWorkspace.forDestination(output).journal(), true);
             var statement = connection.createStatement();
             var row = statement.executeQuery("SELECT input_path, output_path, size, state FROM task")) {
            row.next();
            assertEquals("отчёт.txt", row.getString(1));
            assertEquals("отчёт.txt", row.getString(2));
            assertEquals(5, row.getLong(3));
            assertEquals("queued", row.getString(4));
        }
    }

    @Test
    void existingJournalUsesDefaultProgressiveModeBeforeAndAfterMigration() throws Exception {
        Path output = temporary.resolve("Прежний результат");
        start(sample(output), CompressionSettings.DEFAULT, Parallelism.AUTO, "test");
        var workspace = JobWorkspace.forDestination(output);
        try (var connection = JobJournal.connect(workspace.journal(), false);
             var statement = connection.createStatement()) {
            statement.execute("ALTER TABLE job DROP COLUMN jpeg_progressive");
            statement.execute("ALTER TABLE job DROP COLUMN compress_images");
            statement.execute("ALTER TABLE job DROP COLUMN compress_documents");
            statement.execute("DROP TABLE verification_issue");
            statement.execute("ALTER TABLE task DROP COLUMN mov_output_path");
            statement.execute("PRAGMA user_version = 7");
        }
        assertTrue(JobJournal.status(output).compression().jpegProgressive());
        try (var ignored = JobJournal.openForExecution(workspace)) {
            assertTrue(JobJournal.status(output).compression().jpegProgressive());
        }
    }

    @Test
    void migratesVersionNineWithoutChangingCompressionSettings() throws Exception {
        Path output = temporary.resolve("Прежний архив");
        var compression = new CompressionSettings(OptionalInt.empty(), CompressionSettings.VideoQuality.ORIGINAL,
                false, false, false);
        start(sample(output), compression, Parallelism.AUTO, "test");
        var workspace = JobWorkspace.forDestination(output);
        try (var connection = JobJournal.connect(workspace.journal(), false);
             var statement = connection.createStatement()) {
            statement.execute("DROP TABLE verification_issue");
            statement.execute("ALTER TABLE task DROP COLUMN mov_output_path");
            statement.execute("PRAGMA user_version = 9");
        }
        assertEquals(0, JobJournal.status(output).issues());
        try (var connection = JobJournal.openForExecution(workspace);
             var statement = connection.createStatement();
             var rows = statement.executeQuery("SELECT COUNT(*) FROM verification_issue")) {
            assertTrue(rows.next());
            assertEquals(0, rows.getInt(1));
        }
        assertEquals(compression, JobJournal.status(output).compression());
    }

    @Test
    void readsCommittedStateWhileAnotherConnectionWrites() throws Exception {
        Path output = temporary.resolve("output");
        start(sample(output), CompressionSettings.DEFAULT, Parallelism.AUTO, "test");
        Path database = JobWorkspace.forDestination(output).journal();

        try (var writer = JobJournal.connect(database, false);
             var statement = writer.createStatement()) {
            writer.setAutoCommit(false);
            statement.executeUpdate("UPDATE job SET state = 'running'");
            assertEquals("planned", JobJournal.status(output).state());
            writer.commit();
            assertEquals("running", JobJournal.status(output).state());
        }
        try (var readOnly = JobJournal.connect(database, true);
             var statement = readOnly.createStatement()) {
            assertThrows(SQLException.class, () -> statement.executeUpdate("UPDATE job SET state = 'changed'"));
        }
    }

    @Test
    void locksTheSameDestinationAndReleasesItOnClose() throws Exception {
        var workspace = JobWorkspace.forDestination(temporary.resolve("output"));
        try (var ignored = workspace.lock()) {
            assertThrows(IOException.class, workspace::lock);
        }
        try (var ignored = workspace.lock()) {
            assertThrows(IOException.class, workspace::lock);
        }
    }

    @Test
    void refusesNonemptyOrExistingJobDestinations() throws Exception {
        Path target = Files.createDirectory(temporary.resolve("output"));
        var plan = sample(target);
        Path existing = Files.writeString(target.resolve("keep.txt"), "keep");
        assertThrows(IOException.class, () -> start(plan, CompressionSettings.DEFAULT, Parallelism.AUTO, "test"));
        assertEquals("keep", Files.readString(existing));
        assertFalse(Files.exists(JobWorkspace.forDestination(target).journal()));

        Files.delete(existing);
        var first = start(plan, CompressionSettings.DEFAULT, Parallelism.AUTO, "test");
        assertThrows(IOException.class, () -> start(plan, CompressionSettings.DEFAULT, Parallelism.AUTO, "test"));
        assertEquals(first, JobJournal.status(target));
    }

    @Test
    void readingMissingStatusDoesNotCreateWorkspace() throws Exception {
        Path output = temporary.resolve("absent");
        var workspace = JobWorkspace.forDestination(output);

        assertThrows(IOException.class, () -> JobJournal.status(output));
        assertFalse(Files.exists(output));
        assertFalse(Files.exists(workspace.serviceDirectory()));
    }

    private ArchivePlan sample(Path output) throws IOException {
        Path input = Files.createDirectory(temporary.resolve("Входная папка"));
        Files.writeString(input.resolve("отчёт.txt"), "12345");
        Files.createDirectory(input.resolve("empty"));
        return new ArchivePlanner().analyze(input, output, Parallelism.AUTO);
    }

    private JobJournal.Snapshot start(ArchivePlan plan, CompressionSettings settings, Parallelism parallelism, String version)
            throws IOException, SQLException {
        var workspace = JobWorkspace.forDestination(plan.paths().output());
        try (var ignored = workspace.lock()) {
            JobJournal.initialize(workspace, plan, settings, parallelism, version);
            return JobJournal.read(workspace);
        }
    }
}
