package archivecompressor.engine;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Objects;
import java.util.function.BiConsumer;
import java.util.function.LongConsumer;

import static java.nio.file.LinkOption.NOFOLLOW_LINKS;
import static java.nio.file.StandardCopyOption.ATOMIC_MOVE;
import static java.nio.file.StandardCopyOption.REPLACE_EXISTING;
import static java.nio.file.StandardOpenOption.CREATE_NEW;
import static java.nio.file.StandardOpenOption.READ;
import static java.nio.file.StandardOpenOption.WRITE;

final class VerifiedCopy {
    static final class CopyFailure extends IOException {
        final String code;

        CopyFailure(String code, Path path) {
            super(code + ": " + path);
            this.code = code;
        }
    }

    static void ensureDirectory(Path root, Path relative, boolean create) throws IOException {
        requireDirectory(root);
        if (relative == null) {
            return;
        }
        requireRelative(relative);
        Path current = root;
        for (Path name : relative) {
            current = current.resolve(name);
            if (create) {
                try {
                    Files.createDirectory(current);
                } catch (FileAlreadyExistsException ignored) {
                    // Verify the existing entry before descending into it.
                }
            }
            requireDirectory(current);
        }
    }

    static Path destination(Path root, Path relative, boolean createParents) throws IOException {
        requireRelative(relative);
        ensureDirectory(root, relative.getParent(), createParents);
        return root.resolve(relative);
    }

    static void requireDirectory(Path path) throws IOException {
        var attributes = Files.readAttributes(path, BasicFileAttributes.class, NOFOLLOW_LINKS);
        if (!attributes.isDirectory() || attributes.isOther() || attributes.isSymbolicLink()) {
            throw new CopyFailure("unsafe_directory", path);
        }
    }

    private static void requireRelative(Path relative) throws IOException {
        if (relative.getRoot() != null || relative.toString().isBlank() || !relative.normalize().equals(relative)
                || relative.startsWith("..")) {
            throw new CopyFailure("unsafe_path", relative);
        }
    }

    static String stage(Path input, ArchivePlan.FileTask file, Path temporary) throws IOException {
        return stage(input, file, temporary, (stage, bytes) -> {});
    }

    static String stage(Path input, ArchivePlan.FileTask file, Path temporary, BiConsumer<String, Long> progress) throws IOException {
        Path original = destination(input, file.relativePath(), false);
        BasicFileAttributes initial = validateSource(original, file);
        if (ArchivePlanner.hasAlternateStreams(original)) {
            String before = hash(original);
            String streams = streamHash(original);
            try {
                Files.copy(original, temporary, java.nio.file.StandardCopyOption.COPY_ATTRIBUTES, NOFOLLOW_LINKS);
                BasicFileAttributes after = validateSource(original, file);
                if (!Objects.equals(initial.fileKey(), after.fileKey()) || !before.equals(hash(original))
                        || !streams.equals(streamHash(original))) throw new CopyFailure("source_changed", original);
                if (!before.equals(hash(temporary)) || !streams.equals(streamHash(temporary)))
                    throw new CopyFailure("checksum_mismatch", temporary);
                return before;
            } catch (IOException | RuntimeException ex) {
                Files.deleteIfExists(temporary);
                throw ex;
            }
        }
        String initialStreams = streamHash(original);
        String before = hash(original, stage(progress, "checking_source"));
        boolean created = false;
        try {
            try (var source = FileChannel.open(original, READ, NOFOLLOW_LINKS);
                 var output = FileChannel.open(temporary, CREATE_NEW, WRITE, NOFOLLOW_LINKS)) {
                created = true;
                var buffer = ByteBuffer.allocate(128 * 1024);
                long bytes = 0;
                var copied = stage(progress, "copying");
                while (source.read(buffer) >= 0) {
                    if (Thread.currentThread().isInterrupted()) {
                        throw new java.io.InterruptedIOException("Copy interrupted");
                    }
                    buffer.flip();
                    bytes += buffer.remaining();
                    if (bytes > file.size()) {
                        throw new CopyFailure("source_changed", original);
                    }
                    while (buffer.hasRemaining()) {
                        output.write(buffer);
                    }
                    buffer.clear();
                    copied.accept(bytes);
                }
                if (bytes != file.size()) {
                    throw new CopyFailure("source_changed", original);
                }
                output.force(true);
            }
            var candidate = CandidateFile.inspect(temporary, stage(progress, "checking_result"));
            validateSource(original, file);
            String after = hash(original, stage(progress, "rechecking_source"));
            BasicFileAttributes finalState = validateSource(original, file);
            if (!Objects.equals(initial.fileKey(), finalState.fileKey()) || !before.equals(after)
                    || !initialStreams.equals(streamHash(original)) || !initialStreams.equals(streamHash(temporary))) {
                throw new CopyFailure("source_changed", original);
            }
            if (candidate.bytes() != file.size() || !before.equals(candidate.sha256())) {
                throw new CopyFailure("checksum_mismatch", temporary);
            }
            try {
                Files.setLastModifiedTime(temporary, file.modified());
            } catch (IOException ignored) {
                // Preserve timestamps when the destination permits it.
            }
            return candidate.sha256();
        } catch (IOException | RuntimeException ex) {
            if (created) {
                try {
                    Files.deleteIfExists(temporary);
                } catch (IOException cleanupError) {
                    ex.addSuppressed(cleanupError);
                }
            }
            throw ex;
        }
    }

    private static LongConsumer stage(BiConsumer<String, Long> progress, String label) {
        progress.accept(label, 0L);
        return bytes -> progress.accept(label, bytes);
    }

    private static BasicFileAttributes validateSource(Path original, ArchivePlan.FileTask expected) throws IOException {
        var state = Files.readAttributes(original, BasicFileAttributes.class, NOFOLLOW_LINKS);
        if (!state.isRegularFile() || state.isOther() || state.isSymbolicLink() || state.size() != expected.size()
                || !state.lastModifiedTime().equals(expected.modified())) {
            throw new CopyFailure("source_changed", original);
        }
        return state;
    }

    static String sourceHash(Path input, ArchivePlan.FileTask expected) throws IOException {
        Path original = destination(input, expected.relativePath(), false);
        if (ArchivePlanner.hasAlternateStreams(original)) throw new CopyFailure("source_changed", original);
        var first = validateSource(original, expected);
        String hash = hash(original);
        if (!Objects.equals(first.fileKey(), validateSource(original, expected).fileKey()) || ArchivePlanner.hasAlternateStreams(original)) {
            throw new CopyFailure("source_changed", original);
        }
        return hash;
    }

    static void publish(Path temporary, Path output) throws IOException {
        publish(temporary, output, false);
    }

    static void requirePublishTarget(Path output, boolean overwrite) throws IOException {
        try {
            var attributes = Files.readAttributes(output, BasicFileAttributes.class, NOFOLLOW_LINKS);
            if (!overwrite || !attributes.isRegularFile() || attributes.isOther() || attributes.isSymbolicLink()
                    || ArchivePlanner.hasAlternateStreams(output)) {
                throw new CopyFailure("output_conflict", output);
            }
        } catch (NoSuchFileException ex) {
            // A missing file is a valid publication target.
        }
    }

    static void publish(Path temporary, Path output, boolean overwrite) throws IOException {
        requirePublishTarget(output, overwrite);
        var storage = Files.getFileStore(output.getParent());
        var stagingStorage = Files.getFileStore(temporary);
        if (!System.getProperty("os.name").startsWith("Windows") || output.toString().startsWith("\\\\")
                || !storage.type().equalsIgnoreCase("NTFS") || !stagingStorage.type().equalsIgnoreCase("NTFS")) {
            throw new CopyFailure("unsupported_publication_volume", output);
        }
        // Windows reports long paths with an extended drive prefix, which changes FileStore.equals.
        if (!storage.equals(stagingStorage) && (!output.getRoot().equals(temporary.getRoot())
                || !storage.getAttribute("volume:vsn").equals(stagingStorage.getAttribute("volume:vsn")))) {
            throw new CopyFailure("unsupported_publication_volume", output);
        }
        try {
            if (overwrite) {
                Files.move(temporary, output, ATOMIC_MOVE, REPLACE_EXISTING);
            } else {
                // Same-volume Windows moves without flags use MoveFileEx without REPLACE_EXISTING.
                Files.move(temporary, output);
            }
        } catch (FileAlreadyExistsException ex) {
            throw new CopyFailure("output_conflict", output);
        }
    }

    static boolean canRetryPublication(Path target, Path staged, String hash, boolean overwrite) throws IOException {
        return !Files.exists(target, NOFOLLOW_LINKS) || overwrite && matches(staged, hash);
    }

    static boolean matches(Path path, String expected) throws IOException {
        return matches(path, expected, null);
    }

    static boolean matches(Path path, String expected, String expectedStreams) throws IOException {
        try {
            var attributes = Files.readAttributes(path, BasicFileAttributes.class, NOFOLLOW_LINKS);
            return attributes.isRegularFile() && !attributes.isOther() && !attributes.isSymbolicLink()
                    && (expectedStreams == null ? !ArchivePlanner.hasAlternateStreams(path)
                        : streamHash(path).equals(expectedStreams)) && hash(path).equals(expected);
        } catch (NoSuchFileException ex) {
            return false;
        }
    }

    static String streamHash(Path path) throws IOException {
        final MessageDigest digest;
        try { digest = MessageDigest.getInstance("SHA-256"); }
        catch (NoSuchAlgorithmException ex) { throw new IllegalStateException(ex); }
        var view = Files.getFileAttributeView(path, java.nio.file.attribute.UserDefinedFileAttributeView.class, NOFOLLOW_LINKS);
        if (view == null || !Files.getFileStore(path.getParent()).supportsFileAttributeView(java.nio.file.attribute.UserDefinedFileAttributeView.class))
            return HexFormat.of().formatHex(digest.digest());
        var names = new java.util.ArrayList<>(ArchivePlanner.alternateStreamNames(view.list()));
        names.sort(String::compareTo);
        for (String name : names) {
            byte[] encoded = name.getBytes(java.nio.charset.StandardCharsets.UTF_8);
            digest.update(ByteBuffer.allocate(4).putInt(encoded.length).array());
            digest.update(encoded);
            var contentDigest = MessageDigestHolder.sha256();
            try (var stream = new java.io.FileInputStream(path.toString() + ":" + name)) {
                byte[] buffer = new byte[128 * 1024];
                for (int count; (count = stream.read(buffer)) != -1;) contentDigest.update(buffer, 0, count);
            }
            digest.update(contentDigest.digest());
        }
        return HexFormat.of().formatHex(digest.digest());
    }

    private static final class MessageDigestHolder {
        static MessageDigest sha256() {
            try { return MessageDigest.getInstance("SHA-256"); }
            catch (NoSuchAlgorithmException ex) { throw new IllegalStateException(ex); }
        }
    }

    static String hash(Path path) throws IOException {
        return hash(path, ignored -> {});
    }

    static String hash(Path path, LongConsumer progress) throws IOException {
        final MessageDigest digest;
        try {
            digest = MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 unavailable", ex);
        }
        try (var file = Files.newByteChannel(path, READ, NOFOLLOW_LINKS)) {
            var buffer = ByteBuffer.allocate(128 * 1024);
            long bytes = 0;
            while (file.read(buffer) >= 0) {
                if (Thread.currentThread().isInterrupted()) {
                    throw new java.io.InterruptedIOException("Hash interrupted");
                }
                buffer.flip();
                bytes += buffer.remaining();
                digest.update(buffer);
                buffer.clear();
                progress.accept(bytes);
            }
        }
        return HexFormat.of().formatHex(digest.digest());
    }
}
