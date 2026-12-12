package archivecompressor.cli;

import archivecompressor.engine.CopyJob;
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
            case RUN, RESUME -> copy(request, out, err, version);
            case STATUS -> status(request, out, err);
            case PAUSE -> failure(request, out, err, 4, "command_unavailable", "Команда пока не подключена в этой сборке.");
        };
    }

    private static int copy(Cli.Request request, PrintWriter out, PrintWriter err, String version) {
        try {
            var engine = new CopyJob();
            var job = request.command() == Cli.Command.RUN
                    ? engine.start(request.input().orElseThrow(), request.output(), request.compression().orElseThrow(),
                            request.jobs().orElseThrow(), version)
                    : engine.resume(request.output());
            printSnapshot(request, out, job);
            return job.state().equals("completed_with_exceptions") ? 3 : 0;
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
            out.printf("Задание %s: %s. Скопировано %d из %d файлов, исключений %d, байт %d.%n",
                    job.jobId(), job.state(), job.copied(), job.files(), job.issues() + job.errors(), job.processedBytes());
            return;
        }
        Map<String, Object> response = summary(request);
        response.put("jobId", job.jobId());
        response.put("outcome", job.state());
        response.put("files", job.files());
        response.put("sourceBytes", job.sourceBytes());
        response.put("issues", job.issues());
        response.put("copied", job.copied());
        response.put("errors", job.errors());
        response.put("processedBytes", job.processedBytes());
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
