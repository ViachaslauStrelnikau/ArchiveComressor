package archivecompressor.engine;

import java.io.IOException;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.HashSet;
import java.util.Locale;
import java.util.TreeSet;

final class Jpeg2000Outputs {
    private Jpeg2000Outputs() {}

    static boolean isJp2(Path path) {
        return path.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".jp2");
    }

    static void reserve(Connection connection, ArchivePlan plan, boolean preserveDestination) throws IOException, SQLException {
        if (plan.files().stream().noneMatch(file -> isJp2(file.relativePath()))) return;
        var reserved = new TreeSet<>(String.CASE_INSENSITIVE_ORDER);
        plan.files().forEach(file -> reserved.add(file.outputPath().toString()));
        plan.directories().forEach(path -> reserved.add(path.toString()));
        plan.issues().forEach(issue -> reserved.add(issue.relativePath().toString()));
        var scanned = new HashSet<Path>();
        // This legacy column holds the alternate path for any converted output.
        try (var update = connection.prepareStatement("UPDATE task SET mov_output_path = ? WHERE input_path = ?")) {
            for (var file : plan.files()) {
                if (!isJp2(file.relativePath())) continue;
                Path original = file.outputPath(), parent = original.getParent();
                if (preserveDestination && scanned.add(parent)) MovOutputs.reserveExisting(plan.paths().output(), parent, reserved);
                String name = original.getFileName().toString();
                String stem = name.substring(0, name.length() - 4);
                Path candidate = original.resolveSibling(stem + ".jpg");
                if (!reserved.add(candidate.toString())) {
                    candidate = original.resolveSibling(stem + "-jp2.jpg");
                    for (int suffix = 2; !reserved.add(candidate.toString()); suffix++)
                        candidate = original.resolveSibling(stem + "-jp2-" + suffix + ".jpg");
                }
                update.setString(1, candidate.toString());
                update.setString(2, file.relativePath().toString());
                update.executeUpdate();
            }
        }
    }
}
