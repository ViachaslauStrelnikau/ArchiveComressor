package archivecompressor.engine;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;

import static java.nio.file.LinkOption.NOFOLLOW_LINKS;
import static java.nio.file.StandardCopyOption.ATOMIC_MOVE;
import static java.nio.file.StandardCopyOption.REPLACE_EXISTING;

final class JobReport {
    private JobReport() {}

    static void write(JobWorkspace workspace, Connection connection, String version) throws IOException, SQLException {
        workspace.requireServiceDirectory();
        Path target = workspace.report();
        if (Files.exists(target, NOFOLLOW_LINKS) && !Files.isRegularFile(target, NOFOLLOW_LINKS)) {
            throw new IOException("Существующий путь отчёта нельзя использовать: " + target);
        }
        Path temporary = Files.createTempFile(workspace.serviceDirectory(), "report-", ".csv");
        try {
            try (var writer = Files.newBufferedWriter(temporary, StandardCharsets.UTF_8);
                 var statement = connection.createStatement();
                 var rows = statement.executeQuery("""
                         SELECT task.input_path, task.output_path, task.size, task.state, task.output_hash, task.error_code,
                                archive.output_path AS archive_path,
                                CASE WHEN task.ordinal = (SELECT MIN(member.ordinal) FROM task member
                                                          WHERE member.archive_ref = archive.id)
                                     THEN archive.result_bytes END AS result_bytes,
                                CASE WHEN task.ordinal = (SELECT MIN(member.ordinal) FROM task member
                                                          WHERE member.archive_ref = archive.id)
                                     THEN archive.source_bytes - archive.result_bytes END AS saved_bytes,
                                CASE WHEN archive.id IS NOT NULL THEN (SELECT version FROM tool WHERE name = '7z')
                                     WHEN task.state = 'optimized' AND task.error_code IN ('jpegli_verified', 'jpegli_encoded')
                                         THEN (SELECT version FROM tool WHERE name = 'cjpegli')
                                     WHEN task.state = 'optimized' AND task.category = 'JPEG'
                                         THEN (SELECT version FROM tool WHERE name = 'jpegtran')
                                     WHEN task.state = 'optimized' AND task.category = 'PNG'
                                         THEN (SELECT version FROM tool WHERE name = 'oxipng')
                                     WHEN task.state = 'optimized' AND task.category = 'VIDEO'
                                         THEN (SELECT version FROM tool WHERE name = 'ffmpeg')
                                     END AS tool_version, task.result_bytes AS file_bytes
                         FROM task LEFT JOIN zip_group archive ON archive.id = task.archive_ref AND task.state = 'archived'
                         UNION ALL
                         SELECT path, NULL, NULL, 'excluded', NULL, reason, NULL, NULL, NULL, NULL, NULL FROM issue
                         ORDER BY input_path
                         """)) {
                writer.write('\ufeff');
                writer.write(row("Исходный путь", "Путь результата", "Исходных байт", "Действие",
                        "Причина", "SHA-256", "Версия", "Байт в ZIP", "Экономия ZIP, байт", "Версия инструмента",
                        "Байт в выходном файле"));
                while (rows.next()) {
                    String state = rows.getString("state");
                    String archive = rows.getString("archive_path");
                    boolean completed = state.equals("copied") || state.equals("optimized") || archive != null;
                    String input = rows.getString("input_path");
                    String output = archive == null ? rows.getString("output_path")
                            : archive + "#" + Path.of(input).getFileName();
                    writer.write(row(input, completed ? output : null,
                            rows.getString("size"), state, rows.getString("error_code"),
                            completed ? rows.getString("output_hash") : null, version,
                            rows.getString("result_bytes"), rows.getString("saved_bytes"), rows.getString("tool_version"),
                            completed ? rows.getString("file_bytes") : null));
                }
            }
            Files.move(temporary, target, ATOMIC_MOVE, REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(temporary);
        }
    }

    private static String row(String... values) {
        var result = new StringBuilder();
        for (String value : values) {
            if (!result.isEmpty()) {
                result.append(',');
            }
            result.append('"');
            if (value != null) {
                String significant = value.stripLeading();
                if (!significant.isEmpty() && "=+-@＝＋－＠".indexOf(significant.charAt(0)) >= 0
                        || !value.isEmpty() && (value.charAt(0) == '\t' || value.charAt(0) == '\r' || value.charAt(0) == '\n')) {
                    result.append('\'');
                }
                result.append(value.replace("\"", "\"\""));
            }
            result.append('"');
        }
        return result.append("\r\n").toString();
    }
}
