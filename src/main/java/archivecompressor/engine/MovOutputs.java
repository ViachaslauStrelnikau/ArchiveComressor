package archivecompressor.engine;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.HashSet;
import java.util.TreeSet;

final class MovOutputs {
    private MovOutputs() {}

    static boolean isMov(Path path) {
        return path.getFileName().toString().toLowerCase(java.util.Locale.ROOT).endsWith(".mov");
    }

    static void reserve(Connection connection, ArchivePlan plan, boolean preserveDestination) throws IOException, SQLException {
        if (plan.files().stream().noneMatch(file -> isMov(file.relativePath()))) {
            return;
        }
        var reserved = new TreeSet<>(String.CASE_INSENSITIVE_ORDER);
        plan.files().forEach(file -> reserved.add(file.outputPath().toString()));
        plan.directories().forEach(path -> reserved.add(path.toString()));
        plan.issues().forEach(issue -> reserved.add(issue.relativePath().toString()));
        var scanned = new HashSet<Path>();
        try (var update = connection.prepareStatement("UPDATE task SET mov_output_path = ? WHERE input_path = ?")) {
            for (var file : plan.files()) {
                if (!isMov(file.relativePath())) {
                    continue;
                }
                Path original = file.outputPath();
                Path parent = original.getParent();
                if (preserveDestination && scanned.add(parent)) {
                    reserveExisting(plan.paths().output(), parent, reserved);
                }
                String name = original.getFileName().toString();
                String stem = name.substring(0, name.length() - 4);
                Path candidate = original.resolveSibling(stem + ".mp4");
                if (!reserved.add(candidate.toString())) {
                    candidate = original.resolveSibling(stem + "-mov.mp4");
                    for (int suffix = 2; !reserved.add(candidate.toString()); suffix++) {
                        candidate = original.resolveSibling(stem + "-mov-" + suffix + ".mp4");
                    }
                }
                update.setString(1, candidate.toString());
                update.setString(2, file.relativePath().toString());
                update.executeUpdate();
            }
        }
    }

    private static void reserveExisting(Path root, Path parent, TreeSet<String> reserved) throws IOException {
        try {
            VerifiedCopy.ensureDirectory(root, parent, false);
        } catch (NoSuchFileException ex) {
            return;
        } catch (VerifiedCopy.CopyFailure ex) {
            if ("unsafe_directory".equals(ex.code)) {
                // The normal publication checks report a conflict in this parent.
                return;
            }
            throw ex;
        }
        try (var entries = Files.newDirectoryStream(parent == null ? root : root.resolve(parent))) {
            for (Path entry : entries) {
                reserved.add(root.relativize(entry).toString());
            }
        }
    }
}
