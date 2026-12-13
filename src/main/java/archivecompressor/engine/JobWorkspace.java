package archivecompressor.engine;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Locale;

import static java.nio.file.LinkOption.NOFOLLOW_LINKS;
import static java.nio.file.StandardOpenOption.CREATE;
import static java.nio.file.StandardOpenOption.WRITE;

public record JobWorkspace(Path destination, Path serviceDirectory) {
    private static final String SERVICE_PREFIX = ".archive-compress-";

    public static JobWorkspace forDestination(Path destination) throws IOException {
        Path real = ArchivePaths.resolveDestination(destination);
        if (real.getParent() == null) {
            throw new IOException("Для назначения укажите папку внутри тома.");
        }
        try {
            var digest = MessageDigest.getInstance("SHA-256");
            byte[] key = digest.digest(real.toString().toLowerCase(Locale.ROOT).getBytes(StandardCharsets.UTF_8));
            String directory = SERVICE_PREFIX + HexFormat.of().formatHex(key, 0, 16);
            return new JobWorkspace(real, real.resolveSibling(directory));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 unavailable", ex);
        }
    }

    public Path journal() {
        return serviceDirectory.resolve("journal.sqlite");
    }

    public Path report() {
        return serviceDirectory.resolve("report.csv");
    }

    String key() {
        return serviceDirectory.getFileName().toString().substring(SERVICE_PREFIX.length());
    }

    public Lock lock() throws IOException {
        Files.createDirectories(serviceDirectory.getParent());
        try {
            Files.createDirectory(serviceDirectory);
        } catch (FileAlreadyExistsException ignored) {
            requireServiceDirectory();
        }
        return acquire(serviceDirectory.resolve("writer.lock"), true);
    }

    Lock lockExisting() throws IOException {
        requireServiceDirectory();
        return acquire(serviceDirectory.resolve("writer.lock"), false);
    }

    Lock acquire(Path lockFile, boolean create) throws IOException {
        FileChannel channel = create ? FileChannel.open(lockFile, CREATE, WRITE, NOFOLLOW_LINKS)
                : FileChannel.open(lockFile, WRITE, NOFOLLOW_LINKS);
        try {
            try {
                FileLock lock = channel.tryLock();
                if (lock != null) {
                    return new Lock(channel, lock);
                }
            } catch (OverlappingFileLockException ignored) {
                // A writer in this JVM already holds the lock.
            }
            throw new IOException("Назначение занято другим запуском: " + destination);
        } catch (IOException | RuntimeException ex) {
            try {
                channel.close();
            } catch (IOException closeError) {
                ex.addSuppressed(closeError);
            }
            throw ex;
        }
    }

    void requireServiceDirectory() throws IOException {
        var attributes = Files.readAttributes(serviceDirectory, BasicFileAttributes.class, NOFOLLOW_LINKS);
        if (!attributes.isDirectory() || attributes.isOther() || attributes.isSymbolicLink()) {
            throw new IOException("Служебный путь должен быть обычной папкой: " + serviceDirectory);
        }
    }

    boolean writerActive() throws IOException {
        requireServiceDirectory();
        try (var channel = FileChannel.open(serviceDirectory.resolve("writer.lock"), WRITE, NOFOLLOW_LINKS)) {
            try (var lock = channel.tryLock()) {
                return lock == null;
            } catch (OverlappingFileLockException ex) {
                return true;
            }
        }
    }

    public record Lock(FileChannel channel, FileLock lock) implements AutoCloseable {
        @Override
        public void close() throws IOException {
            try (channel; lock) {
                // This closes the lock before its channel.
            }
        }
    }
}
