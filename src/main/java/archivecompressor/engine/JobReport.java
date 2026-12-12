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
                         SELECT input_path, output_path, size, state, output_hash, error_code FROM task
                         UNION ALL
                         SELECT path, NULL, NULL, 'excluded', NULL, reason FROM issue
                         ORDER BY input_path
                         """)) {
                writer.write('\ufeff');
                writer.write(row("Исходный путь", "Путь результата", "Исходных байт", "Действие",
                        "Причина", "SHA-256", "Версия"));
                while (rows.next()) {
                    String state = rows.getString("state");
                    boolean copied = state.equals("copied");
                    writer.write(row(rows.getString("input_path"), copied ? rows.getString("output_path") : null,
                            rows.getString("size"), state, rows.getString("error_code"),
                            copied ? rows.getString("output_hash") : null, version));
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
