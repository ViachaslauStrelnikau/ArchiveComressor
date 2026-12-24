package archivecompressor.engine;

import archivecompressor.engine.ArchivePlan.Category;
import archivecompressor.engine.ArchivePlan.FileTask;
import archivecompressor.engine.ArchivePlan.Issue;
import archivecompressor.engine.ArchivePlan.Reason;

import java.io.IOException;
import java.nio.file.DirectoryIteratorException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.UserDefinedFileAttributeView;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.TreeSet;
import java.util.function.Consumer;
import java.util.function.BooleanSupplier;
import java.util.concurrent.CancellationException;

import static java.nio.file.LinkOption.NOFOLLOW_LINKS;
import static java.nio.file.StandardOpenOption.READ;

public final class ArchivePlanner {
    public record Scan(Path folder, int files, long bytes) {}

    public ArchivePlan analyze(Path input, Path output, Parallelism jobs) throws IOException {
        return analyze(input, output, jobs, ignored -> {});
    }

    public ArchivePlan analyze(Path input, Path output, Parallelism jobs, Consumer<Scan> progress) throws IOException {
        return analyze(input, output, jobs, true, progress);
    }

    public ArchivePlan analyze(Path input, Path output, Parallelism jobs, boolean includeHidden,
                               Consumer<Scan> progress) throws IOException {
        return analyze(input, output, jobs, includeHidden, progress, () -> false);
    }

    public ArchivePlan analyze(Path input, Path output, Parallelism jobs, boolean includeHidden,
                               Consumer<Scan> progress, BooleanSupplier cancelled) throws IOException {
        checkCancelled(cancelled);
        ArchivePaths paths = ArchivePaths.resolve(input, output);
        Path volumePath = paths.output();
        while (volumePath != null && !Files.exists(volumePath, NOFOLLOW_LINKS)) {
            volumePath = volumePath.getParent();
        }
        if (volumePath == null) {
            throw new IOException("Том назначения недоступен: " + paths.output());
        }
        var files = new ArrayList<FileTask>();
        var directories = new ArrayList<Path>();
        var issues = new ArrayList<Issue>();
        var pending = new ArrayDeque<Child>();
        long bytes = 0;
        long updated = System.nanoTime() - 250_000_000;
        addChildren(paths.input(), false, pending, cancelled);
        while (!pending.isEmpty()) {
            checkCancelled(cancelled);
            Child child = pending.pop();
            Path relative = paths.input().relativize(child.path());
            if (System.nanoTime() - updated >= 250_000_000) {
                progress.accept(new Scan(relative.getParent(), files.size(), bytes));
                updated = System.nanoTime();
            }
            try {
                var attributes = Files.readAttributes(child.path(), BasicFileAttributes.class, NOFOLLOW_LINKS);
                if (attributes.isSymbolicLink() || attributes.isOther()) {
                    issues.add(new Issue(relative, Reason.REPARSE_POINT));
                } else if (!includeHidden && Files.isHidden(child.path())) {
                    continue;
                } else if (attributes.isDirectory()) {
                    addChildren(child.path(), child.collides(), pending, cancelled);
                    if (child.collides()) {
                        issues.add(new Issue(relative, Reason.NAME_COLLISION));
                    } else {
                        directories.add(relative);
                    }
                } else if (!attributes.isRegularFile()) {
                    issues.add(new Issue(relative, Reason.SPECIAL_FILE));
                } else if (child.collides()) {
                    issues.add(new Issue(relative, Reason.NAME_COLLISION));
                } else {
                    try (var ignored = Files.newByteChannel(child.path(), READ, NOFOLLOW_LINKS)) {
                        files.add(new FileTask(relative, relative, attributes.size(), attributes.lastModifiedTime(),
                                Category.from(relative.getFileName())));
                        bytes = Math.addExact(bytes, attributes.size());
                    }
                }
            } catch (IOException ex) {
                issues.add(new Issue(relative, Reason.UNREADABLE));
            }
        }
        int workers = jobs.workers(4L * 1024 * 1024);
        long peak = files.stream().map(file -> { checkCancelled(cancelled); return temporaryEstimate(paths.input(), file); }).sorted(Comparator.reverseOrder())
                .limit(workers).reduce(0L, Math::addExact);
        checkCancelled(cancelled);
        return new ArchivePlan(paths, directories, files, issues, bytes, Files.getFileStore(volumePath).getUsableSpace(), peak);
    }

    public static boolean hasAlternateStreams(Path path) throws IOException {
        return Files.getFileStore(path.getParent()).supportsFileAttributeView(UserDefinedFileAttributeView.class)
                && !alternateStreamNames(Files.getFileAttributeView(path, UserDefinedFileAttributeView.class, NOFOLLOW_LINKS).list()).isEmpty();
    }

    private static long temporaryEstimate(Path input, FileTask file) {
        if (!Jpeg2000Outputs.isJp2(file.relativePath())) return file.size();
        try {
            var image = Jpeg2000Info.inspect(VerifiedCopy.destination(input, file.relativePath(), false));
            return Math.max(file.size(), Jpeg2000Info.reservationBytes(image, file.size()));
        } catch (IOException | ArithmeticException ex) {
            // Unsupported JPEG 2000 files use the ordinary copy path.
            return file.size();
        }
    }

    static List<String> alternateStreamNames(List<String> names) {
        return names.stream().filter(name -> !name.isEmpty()).toList();
    }

    private static void checkCancelled(BooleanSupplier cancelled) {
        if (cancelled.getAsBoolean()) throw new CancellationException("Анализ остановлен.");
    }

    private static void addChildren(Path directory, boolean ancestorCollides, ArrayDeque<Child> pending, BooleanSupplier cancelled) throws IOException {
        var children = new ArrayList<Path>();
        try (var stream = Files.newDirectoryStream(directory)) {
            for (Path child : stream) {
                checkCancelled(cancelled);
                children.add(child);
            }
        } catch (DirectoryIteratorException ex) {
            throw ex.getCause();
        }
        children.sort(Comparator.comparing(path -> path.getFileName().toString()));
        var names = new TreeSet<>(String.CASE_INSENSITIVE_ORDER);
        var ordered = new ArrayList<Child>(children.size());
        for (Path child : children) {
            checkCancelled(cancelled);
            boolean newName = names.add(child.getFileName().toString());
            ordered.add(new Child(child, ancestorCollides || !newName));
        }
        ordered.reversed().forEach(pending::push);
    }

    private record Child(Path path, boolean collides) {}
}
