package archivecompressor.cli;

import archivecompressor.engine.CopyJob;
import archivecompressor.engine.JobControl;
import archivecompressor.engine.JobJournal;

import java.io.IOException;
import java.io.PrintWriter;
import java.sql.SQLException;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.CountDownLatch;

final class JobCommands {
    private JobCommands() {}

    static int execute(Cli.Request request, PrintWriter out, PrintWriter err, String version) {
        return switch (request.command()) {
            case ANALYZE -> AnalyzeCommand.execute(request, out, err);
            case RUN, RESUME -> copy(request, out, err, version);
            case STATUS -> status(request, out, err);
            case PAUSE -> pause(request, out, err);
        };
    }

    private static int copy(Cli.Request request, PrintWriter out, PrintWriter err, String version) {
        var cancellation = new CopyJob.Cancellation();
        var finished = new CountDownLatch(1);
        var shutdown = new Thread(() -> {
            cancellation.stop();
            try {
                finished.await();
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
            }
        }, "archive-compress-stop");
        Runtime.getRuntime().addShutdownHook(shutdown);
        try {
            var engine = new CopyJob();
            var job = request.command() == Cli.Command.RUN
                    ? engine.start(request.input().orElseThrow(), request.output(), request.compression().orElseThrow(),
                            request.jobs().orElseThrow(), version, cancellation)
                    : engine.resume(request.output(), request.jobs(), cancellation);
            printSnapshot(request, out, job);
            return switch (job.state()) {
                case "completed_with_exceptions" -> 3;
                case "paused" -> 10;
                case "stopped" -> 130;
                default -> 0;
            };
        } catch (IOException | SecurityException ex) {
            return failure(request, out, err, 4, "job_unavailable", ex.getMessage());
        } catch (SQLException ex) {
            return failure(request, out, err, 5, "journal_error", ex.getMessage());
        } finally {
            finished.countDown();
            try {
                Runtime.getRuntime().removeShutdownHook(shutdown);
            } catch (IllegalStateException ignored) {
                // The JVM has already received a stop signal.
            }
        }
    }

    private static int pause(Cli.Request request, PrintWriter out, PrintWriter err) {
        try {
            var job = JobControl.pause(request.output());
            printSnapshot(request, out, job);
            if (job.state().equals("paused")) {
                return 0;
            }
            err.println("Запуск завершился или перестал быть активным до подтверждения паузы.");
            return 4;
        } catch (IOException | SecurityException ex) {
            return failure(request, out, err, 4, "journal_unavailable", ex.getMessage());
        } catch (SQLException ex) {
            return failure(request, out, err, 5, "journal_error", ex.getMessage());
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            return failure(request, out, err, 130, "interrupted", "Ожидание паузы прервано.");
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
            out.printf("В работе: %d. В очереди: %d.%n", job.active(), job.queued());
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
        response.put("queued", job.queued());
        response.put("active", job.active());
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
