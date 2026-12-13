package archivecompressor.engine;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.nio.file.AccessDeniedException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.sql.SQLException;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import static java.nio.file.LinkOption.NOFOLLOW_LINKS;
import static java.nio.file.StandardCopyOption.ATOMIC_MOVE;

final class JobHistory {
    private static final Set<String> WORKSPACE_ENTRIES = Set.of("journal.sqlite", "journal.sqlite-shm",
            "journal.sqlite-wal", "journal.sqlite-journal", "report.csv", "writer.lock", "pending");

    private JobHistory() {}

    static Optional<JobJournal.Snapshot> find(JobWorkspace active) throws IOException, SQLException {
        JobWorkspace saved = savedWorkspace(active, root());
        if (!Files.exists(saved.journal(), NOFOLLOW_LINKS)) {
            return Optional.empty();
        }
        return Optional.of(JobJournal.read(saved));
    }

    static JobJournal.Snapshot store(JobWorkspace active, JobJournal.Snapshot outcome) throws IOException, SQLException {
        Path root = ArchivePaths.resolveDestination(root());
        if (root.startsWith(outcome.input()) || root.startsWith(outcome.output())) {
            throw new IOException("История заданий должна находиться вне исходной и выходной папок.");
        }
        Files.createDirectories(root);
        VerifiedCopy.requireDirectory(root);
        JobWorkspace saved = savedWorkspace(active, root);
        var staging = new JobWorkspace(active.destination(), Files.createTempDirectory(root, "job-"));
        try {
            try (var connection = JobJournal.connect(active.journal(), false);
                 var backup = connection.prepareStatement("VACUUM INTO ?")) {
                backup.setString(1, staging.journal().toString());
                backup.execute();
            }
            Files.copy(active.report(), staging.report());
            Files.move(staging.serviceDirectory(), saved.serviceDirectory(), ATOMIC_MOVE);
            return JobJournal.read(saved);
        } finally {
            removeTree(staging.serviceDirectory());
        }
    }

    static void removeWorkspace(JobWorkspace active) throws IOException {
        active.requireServiceDirectory();
        Path directory = active.serviceDirectory();
        try (var entries = Files.newDirectoryStream(directory)) {
            for (Path entry : entries) {
                String name = entry.getFileName().toString();
                if (!WORKSPACE_ENTRIES.contains(name) && !name.matches("report-\\d+\\.csv|initialize-\\d+\\.sqlite")) {
                    throw new IOException("Служебная папка содержит посторонний файл: " + entry);
                }
            }
        }
        Path retired = directory.resolveSibling(".archive-cleanup-" + UUID.randomUUID());
        for (int attempt = 0; ; attempt++) {
            try {
                if (!Files.exists(retired, NOFOLLOW_LINKS)) {
                    Files.move(directory, retired, ATOMIC_MOVE);
                }
                removeTree(retired);
                return;
            } catch (AccessDeniedException ex) {
                if (attempt == 4) {
                    throw ex;
                }
                try {
                    Thread.sleep(100);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new InterruptedIOException("Очистка служебной папки прервана.");
                }
            }
        }
    }

    private static Path root() {
        String configured = System.getProperty("archivecompress.history");
        if (configured != null && !configured.isBlank()) {
            return Path.of(configured).toAbsolutePath().normalize();
        }
        String local = System.getenv("LOCALAPPDATA");
        Path appData = local == null || local.isBlank() ? Path.of(System.getProperty("user.home")) : Path.of(local);
        return appData.resolve("ArchiveCompress").resolve("history");
    }

    private static JobWorkspace savedWorkspace(JobWorkspace active, Path root) {
        return new JobWorkspace(active.destination(), root.resolve(active.key()));
    }

    private static void removeTree(Path root) throws IOException {
        if (!Files.exists(root, NOFOLLOW_LINKS)) {
            return;
        }
        VerifiedCopy.requireDirectory(root);
        Files.walkFileTree(root, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult preVisitDirectory(Path directory, BasicFileAttributes attributes) throws IOException {
                VerifiedCopy.requireDirectory(directory);
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attributes) throws IOException {
                Files.delete(file);
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult postVisitDirectory(Path directory, IOException failure) throws IOException {
                if (failure != null) {
                    throw failure;
                }
                Files.delete(directory);
                return FileVisitResult.CONTINUE;
            }
        });
    }
}
