package archivecompressor.engine;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayDeque;

import static java.nio.file.LinkOption.NOFOLLOW_LINKS;

public enum DestinationMode {
    EMPTY,
    CLEAR,
    REPLACE_FILES;

    void prepare(Path output) throws IOException {
        if (this == EMPTY) {
            JobJournal.checkEmptyDestination(output);
        } else if (this == CLEAR && Files.exists(output, NOFOLLOW_LINKS)) {
            clearContents(output);
        }
        Files.createDirectories(output);
    }

    private record Entry(Path path, boolean readyToDelete) {}

    private static void clearContents(Path output) throws IOException {
        var pending = new ArrayDeque<Entry>();
        enqueueChildren(output, pending);
        while (!pending.isEmpty()) {
            var entry = pending.pop();
            var attributes = Files.readAttributes(entry.path(), BasicFileAttributes.class, NOFOLLOW_LINKS);
            if (!entry.readyToDelete() && attributes.isDirectory() && !attributes.isOther() && !attributes.isSymbolicLink()) {
                pending.push(new Entry(entry.path(), true));
                enqueueChildren(entry.path(), pending);
            } else {
                Files.delete(entry.path());
            }
        }
    }

    private static void enqueueChildren(Path directory, ArrayDeque<Entry> pending) throws IOException {
        VerifiedCopy.requireDirectory(directory);
        try (var entries = Files.newDirectoryStream(directory)) {
            for (Path child : entries) {
                pending.push(new Entry(child, false));
            }
        }
    }
}
