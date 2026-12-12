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

import static java.nio.file.LinkOption.NOFOLLOW_LINKS;
import static java.nio.file.StandardOpenOption.READ;

public final class ArchivePlanner {
    public ArchivePlan analyze(Path input, Path output, Parallelism jobs) throws IOException {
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
        addChildren(paths.input(), false, pending);
        while (!pending.isEmpty()) {
            Child child = pending.pop();
            Path relative = paths.input().relativize(child.path());
            try {
                var attributes = Files.readAttributes(child.path(), BasicFileAttributes.class, NOFOLLOW_LINKS);
                if (attributes.isSymbolicLink() || attributes.isOther()) {
                    issues.add(new Issue(relative, Reason.REPARSE_POINT));
                } else if (attributes.isDirectory()) {
                    addChildren(child.path(), child.collides(), pending);
                    if (child.collides()) {
                        issues.add(new Issue(relative, Reason.NAME_COLLISION));
                    } else {
                        directories.add(relative);
                    }
                } else if (!attributes.isRegularFile()) {
                    issues.add(new Issue(relative, Reason.SPECIAL_FILE));
                } else if (child.collides()) {
                    issues.add(new Issue(relative, Reason.NAME_COLLISION));
                } else if (hasAlternateStreams(child.path())) {
                    issues.add(new Issue(relative, Reason.ALTERNATE_STREAM));
                } else {
                    try (var ignored = Files.newByteChannel(child.path(), READ, NOFOLLOW_LINKS)) {
                        files.add(new FileTask(relative, relative, attributes.size(), attributes.lastModifiedTime(),
                                Category.from(relative.getFileName())));
                    }
                }
            } catch (IOException ex) {
                issues.add(new Issue(relative, Reason.UNREADABLE));
            }
        }
        long bytes = files.stream().mapToLong(FileTask::size).reduce(0, Math::addExact);
        int auto = Math.max(1, Runtime.getRuntime().availableProcessors() - 1);
        long peak = files.stream().map(FileTask::size).sorted(Comparator.reverseOrder())
                .limit(jobs.limit().orElse(auto)).reduce(0L, Math::addExact);
        return new ArchivePlan(paths, directories, files, issues, bytes, Files.getFileStore(volumePath).getUsableSpace(), peak);
    }

    public static boolean hasAlternateStreams(Path path) throws IOException {
        return Files.getFileStore(path.getParent()).supportsFileAttributeView(UserDefinedFileAttributeView.class)
                && !Files.getFileAttributeView(path, UserDefinedFileAttributeView.class, NOFOLLOW_LINKS).list().isEmpty();
    }

    private static void addChildren(Path directory, boolean ancestorCollides, ArrayDeque<Child> pending) throws IOException {
        var children = new ArrayList<Path>();
        try (var stream = Files.newDirectoryStream(directory)) {
            for (Path child : stream) {
                children.add(child);
            }
        } catch (DirectoryIteratorException ex) {
            throw ex.getCause();
        }
        children.sort(Comparator.comparing(path -> path.getFileName().toString()));
        var names = new TreeSet<>(String.CASE_INSENSITIVE_ORDER);
        var ordered = new ArrayList<Child>(children.size());
        for (Path child : children) {
            boolean newName = names.add(child.getFileName().toString());
            ordered.add(new Child(child, ancestorCollides || !newName));
        }
        ordered.reversed().forEach(pending::push);
    }

    private record Child(Path path, boolean collides) {}
}
