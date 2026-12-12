package archivecompressor.cli;

import archivecompressor.engine.ArchivePlanner;
import archivecompressor.engine.JobJournal;

import java.io.IOException;
import java.io.PrintWriter;
import java.sql.SQLException;
import java.util.LinkedHashMap;
import java.util.Map;

final class JobCommands {
    private JobCommands() {}

    static int execute(Cli.Request request, PrintWriter out, PrintWriter err, String version) {
        return switch (request.command()) {
            case ANALYZE -> AnalyzeCommand.execute(request, out, err);
            case RUN -> initialize(request, out, err, version);
            case STATUS -> status(request, out, err);
            case PAUSE, RESUME -> failure(request, out, err, 4, "command_unavailable", "Команда пока не подключена в этой сборке.");
        };
    }

    private static int initialize(Cli.Request request, PrintWriter out, PrintWriter err, String version) {
        try {
            var jobs = request.jobs().orElseThrow();
            var plan = new ArchivePlanner().analyze(request.input().orElseThrow(), request.output(), jobs);
            var job = JobJournal.start(plan, request.compression().orElseThrow(), jobs, version);
            printSnapshot(request, out, job);
            err.println("План сохранён. Выполнение заданий пока не подключено в этой сборке.");
            return 4;
        } catch (IOException | SecurityException ex) {
            return failure(request, out, err, 4, "job_unavailable", ex.getMessage());
        } catch (SQLException ex) {
            return failure(request, out, err, 5, "journal_error", ex.getMessage());
        }
    }

    private static int status(Cli.Request request, PrintWriter out, PrintWriter err) {
        try {
            printSnapshot(request, out, JobJournal.status(request.output()));
            return 0;
        } catch (IOException | SecurityException ex) {
            return failure(request, out, err, 4, "journal_unavailable", ex.getMessage());
        } catch (SQLException ex) {
            return failure(request, out, err, 5, "journal_error", ex.getMessage());
        }
    }

    private static void printSnapshot(Cli.Request request, PrintWriter out, JobJournal.Snapshot job) {
        if (request.format() == Cli.Format.TEXT) {
            out.printf("Задание %s: %s, %d файлов, %d исключений, %d байт.%n",
                    job.jobId(), job.state(), job.files(), job.issues(), job.sourceBytes());
            return;
        }
        Map<String, Object> response = summary(request);
        response.put("jobId", job.jobId());
        response.put("outcome", job.state());
        response.put("files", job.files());
        response.put("sourceBytes", job.sourceBytes());
        response.put("issues", job.issues());
        out.println(Json.encode(response));
    }

    private static int failure(Cli.Request request, PrintWriter out, PrintWriter err, int code, String error, String message) {
        err.println(message);
        if (request.format() != Cli.Format.TEXT) {
            Map<String, Object> response = summary(request);
            response.put("outcome", code == 4 ? "unavailable" : "error");
            response.put("errorCode", error);
            response.put("message", message);
            out.println(Json.encode(response));
        }
        return code;
    }

    private static Map<String, Object> summary(Cli.Request request) {
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("schemaVersion", 1);
        response.put("command", request.command().name().toLowerCase(java.util.Locale.ROOT));
        response.put("event", "summary");
        return response;
    }
}
