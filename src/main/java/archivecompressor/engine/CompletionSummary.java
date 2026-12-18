package archivecompressor.engine;

import java.io.IOException;
import java.nio.file.Path;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;

public record CompletionSummary(Map<Kind, Counts> counts, List<String> issues, List<String> largeFiles) {
    public enum Kind { PHOTOS, DOCUMENTS, VIDEOS }
    public record Counts(int processed, int copied, int failed) {}

    public static CompletionSummary read(JobJournal.Snapshot snapshot) throws IOException, SQLException {
        Path report = snapshot.report().orElseThrow(() -> new IOException("Отчёт задания отсутствует."));
        Path journal = report.resolveSibling("journal.sqlite");
        var counts = new EnumMap<Kind, Counts>(Kind.class);
        var issues = new ArrayList<String>();
        var largeFiles = new ArrayList<String>();
        try (var connection = JobJournal.connect(journal, true);
             var statement = connection.createStatement();
             var tasks = statement.executeQuery("SELECT input_path, category, state, error_code FROM task")) {
            while (tasks.next()) {
                Kind kind = kind(ArchivePlan.Category.valueOf(tasks.getString("category")));
                String state = tasks.getString("state");
                boolean processed = state.equals("optimized") || state.equals("archived");
                if (kind != null) {
                    Counts old = counts.getOrDefault(kind, new Counts(0, 0, 0));
                    counts.put(kind, new Counts(old.processed() + (processed ? 1 : 0),
                            old.copied() + (state.equals("copied") ? 1 : 0),
                            old.failed() + (!processed && !state.equals("copied") ? 1 : 0)));
                }
                if (state.equals("failed")) {
                    issues.add(tasks.getString("input_path") + " — " + failureMessage(tasks.getString("error_code")));
                }
            }
        }
        try (var connection = JobJournal.connect(journal, true);
             var statement = connection.createStatement();
             var rows = statement.executeQuery("SELECT path, reason FROM issue")) {
            while (rows.next()) {
                issues.add(rows.getString(1) + " — " + issueMessage(rows.getString(2)));
            }
        }
        try (var connection = JobJournal.connect(journal, true);
             var statement = connection.createStatement();
             var rows = statement.executeQuery("SELECT kind, path, detail FROM verification_issue")) {
            while (rows.next()) {
                if (rows.getString(1).equals("large")) {
                    largeFiles.add(rows.getString(2) + " — " + rows.getString(3));
                } else {
                    issues.add(rows.getString(2) + " — " + rows.getString(3));
                }
            }
        }
        return new CompletionSummary(Map.copyOf(counts), List.copyOf(issues), List.copyOf(largeFiles));
    }

    static String issueMessage(String reason) {
        if (reason == null) {
            return "Не удалось обработать объект. Подробности в отчёте.";
        }
        return switch (reason) {
            case "ALTERNATE_STREAM" ->
                    "Файл пропущен, потому что содержит дополнительные данные, которые приложение не может сохранить.";
            case "REPARSE_POINT" -> "Ссылка или специальная папка пропущена.";
            case "SPECIAL_FILE" -> "Объект пропущен, потому что он не является обычным файлом.";
            case "UNREADABLE" -> "Не удалось прочитать файл или папку.";
            case "NAME_COLLISION" -> "Не удалось сохранить имя из-за совпадения с другим именем.";
            case "DESTINATION_CONFLICT" -> "Не удалось создать папку в месте назначения.";
            default -> "Не удалось обработать объект. Подробности в отчёте.";
        };
    }

    static String failureMessage(String reason) {
        if (reason == null) {
            return "Не удалось обработать файл. Подробности в отчёте.";
        }
        return switch (reason) {
            case "source_changed" -> "Исходный файл изменился во время обработки.";
            case "network_timeout" -> "Не удалось прочитать или сохранить файл: истекло время ожидания сети.";
            case "network_disconnected" -> "Не удалось прочитать или сохранить файл: сетевое подключение недоступно.";
            case "file_busy" -> "Не удалось обработать файл: его использует другая программа.";
            case "checksum_mismatch" -> "Проверка содержимого файла не прошла.";
            case "output_conflict" -> "Файл с таким именем уже есть в папке назначения.";
            case "unsafe_directory", "unsafe_path" -> "Не удалось безопасно использовать путь к файлу.";
            case "unsupported_publication_volume" -> "Не удалось безопасно сохранить файл на выбранном диске.";
            case "read_error" -> "Не удалось прочитать файл.";
            default -> "Не удалось обработать файл. Подробности в отчёте.";
        };
    }

    private static Kind kind(ArchivePlan.Category category) {
        return switch (category) {
            case JPEG, PNG, IMAGE -> Kind.PHOTOS;
            case DOCUMENT, OTHER -> Kind.DOCUMENTS;
            case VIDEO -> Kind.VIDEOS;
        };
    }
}
