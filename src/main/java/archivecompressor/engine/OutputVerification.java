package archivecompressor.engine;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;

import static java.nio.file.LinkOption.NOFOLLOW_LINKS;

final class OutputVerification {
    static final long LARGE_FILE_BYTES = 700_000_000L;
    private OutputVerification() {}

    static void createSchema(Statement statement) throws SQLException {
        statement.execute("""
                CREATE TABLE verification_issue (
                    kind TEXT NOT NULL, ordinal INTEGER NOT NULL,
                    path TEXT NOT NULL, detail TEXT NOT NULL,
                    PRIMARY KEY (kind, ordinal)
                )
                """);
    }

    static void clear(Connection connection) throws SQLException {
        try (var statement = connection.createStatement()) {
            statement.executeUpdate("DELETE FROM verification_issue");
        }
    }

    static String check(Connection connection, Path root, JournalTasks journal, CopyJob.Cancellation cancellation)
            throws SQLException {
        try (var query = connection.createStatement();
             var rows = query.executeQuery("""
                     SELECT 'directory' AS kind, ordinal, path, NULL AS bytes, 'directory' AS state FROM directory
                     UNION ALL
                     SELECT 'file', task.ordinal,
                            COALESCE(archive.output_path,
                                     CASE WHEN task.state = 'optimized' THEN task.mov_output_path END, task.output_path),
                            CASE WHEN archive.id IS NOT NULL THEN archive.result_bytes
                                 WHEN task.state = 'copied' THEN COALESCE(task.result_bytes, task.size)
                                 ELSE task.result_bytes END,
                            task.state
                     FROM task LEFT JOIN zip_group archive
                         ON archive.id = task.archive_ref AND task.state = 'archived'
                     """);
             var insert = connection.prepareStatement("INSERT INTO verification_issue VALUES (?, ?, ?, ?)")) {
            long checked = 0;
            while (rows.next()) {
                if (cancellation.stopped()) {
                    return "stopped";
                }
                if (checked++ % 256 == 0 && journal.pauseRequested()) {
                    return "paused";
                }
                String kind = rows.getString("kind");
                String path = rows.getString("path");
                long bytes = rows.getLong("bytes");
                Long expected = rows.wasNull() ? null : bytes;
                String detail = switch (rows.getString("state")) {
                    case "directory" -> checkDirectory(root, Path.of(path));
                    case "copied", "optimized", "archived" -> checkFile(root, Path.of(path), expected);
                    default -> "Выходной файл не создан.";
                };
                if (detail != null) {
                    insert.setString(1, kind);
                    insert.setLong(2, rows.getLong("ordinal"));
                    insert.setString(3, path);
                    insert.setString(4, detail);
                    insert.executeUpdate();
                } else if (kind.equals("file") && expected != null && isLarge(expected)) {
                    insert.setString(1, "large");
                    insert.setLong(2, rows.getLong("ordinal"));
                    insert.setString(3, path);
                    insert.setString(4, "Размер файла превышает 700 МБ.");
                    insert.executeUpdate();
                }
            }
        }
        if (cancellation.stopped()) {
            return "stopped";
        }
        return journal.pauseRequested() ? "paused" : null;
    }

    static boolean isLarge(long bytes) {
        return bytes > LARGE_FILE_BYTES;
    }

    private static String checkDirectory(Path root, Path path) {
        try {
            VerifiedCopy.ensureDirectory(root, path, false);
            return null;
        } catch (NoSuchFileException ex) {
            return "Выходная папка отсутствует.";
        } catch (IOException ex) {
            return "Не удалось проверить выходную папку.";
        }
    }

    private static String checkFile(Path root, Path path, Long expectedBytes) {
        try {
            Path file = VerifiedCopy.destination(root, path, false);
            var attributes = Files.readAttributes(file, BasicFileAttributes.class, NOFOLLOW_LINKS);
            if (!attributes.isRegularFile() || attributes.isOther() || attributes.isSymbolicLink()) {
                return "Путь результата не является обычным файлом.";
            }
            if (expectedBytes != null && attributes.size() != expectedBytes) {
                return "Размер выходного файла: ожидалось %d байт, найдено %d."
                        .formatted(expectedBytes, attributes.size());
            }
            return null;
        } catch (NoSuchFileException ex) {
            return "Выходной файл отсутствует.";
        } catch (IOException ex) {
            return "Не удалось проверить выходной файл.";
        }
    }
}
