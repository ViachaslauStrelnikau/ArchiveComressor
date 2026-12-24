package archivecompressor.engine;

import java.io.IOException;
import java.nio.file.Path;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;

public record ReportDetails(CompletionSummary summary, List<Entry> entries) {
    public record Entry(String source, String destination, String action) {}

    public static ReportDetails read(JobJournal.Snapshot snapshot) throws IOException, SQLException {
        Path report = snapshot.report().orElseThrow(() -> new IOException("Отчёт задания отсутствует."));
        var entries = new ArrayList<Entry>();
        try (var connection = JobJournal.connect(report.resolveSibling("journal.sqlite"), true);
             var statement = connection.createStatement();
             var rows = statement.executeQuery("""
                     SELECT task.input_path, task.state, task.error_code, verification.detail,
                            CASE WHEN task.state = 'archived' THEN archive.output_path
                                 WHEN task.state = 'optimized' THEN COALESCE(task.mov_output_path, task.output_path)
                                 WHEN task.state = 'copied' THEN task.output_path END AS destination
                     FROM task LEFT JOIN zip_group archive ON archive.id = task.archive_ref
                     LEFT JOIN verification_issue verification ON verification.kind = 'file' AND verification.ordinal = task.ordinal
                     UNION ALL
                     SELECT issue.path, 'excluded', issue.reason, NULL, NULL FROM issue
                     ORDER BY input_path
                     """)) {
            while (rows.next()) {
                String state = rows.getString("state");
                String source = rows.getString("input_path");
                String destination = rows.getString("destination");
                String action = switch (state) {
                    case "copied" -> "Скопирован без сжатия";
                    case "optimized" -> "Сжат";
                    case "archived" -> "Упакован в ZIP";
                    case "failed" -> CompletionSummary.failureMessage(rows.getString("error_code"));
                    case "excluded" -> CompletionSummary.issueMessage(rows.getString("error_code"));
                    default -> "Не завершён";
                };
                if (rows.getString("detail") != null) {
                    action += " — " + rows.getString("detail");
                }
                entries.add(new Entry(snapshot.input().resolve(source).toString(),
                        destination == null ? "" : snapshot.output().resolve(destination).toString(), action));
            }
        }
        return new ReportDetails(CompletionSummary.read(snapshot), List.copyOf(entries));
    }
}
