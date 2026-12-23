package archivecompressor.cli;

import archivecompressor.engine.CopyJob;
import archivecompressor.engine.JobControl;
import archivecompressor.engine.JobEvent;
import archivecompressor.engine.JobJournal;

import java.io.IOException;
import java.io.PrintWriter;
import java.sql.SQLException;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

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
        long start = System.nanoTime();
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
            var engine = new CopyJob(new ProgressOutput(request, out, err), request.verifyOutput());
            var job = request.command() == Cli.Command.RUN
                    ? engine.start(AnalyzeCommand.plan(request), request.compression().orElseThrow(),
                            request.jobs().orElseThrow(), version, cancellation)
                    : engine.resume(request.output(), request.jobs(), cancellation);
            printSnapshot(request, out, job, TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start));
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
        long start = System.nanoTime();
        try {
            var job = JobControl.pause(request.output());
            printSnapshot(request, out, job, TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start));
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
            printSnapshot(request, out, JobJournal.status(request.output()), null);
            return 0;
        } catch (IOException | SecurityException ex) {
            return failure(request, out, err, 4, "journal_unavailable", ex.getMessage());
        } catch (SQLException ex) {
            return failure(request, out, err, 5, "journal_error", ex.getMessage());
        }
    }

    private static void printSnapshot(Cli.Request request, PrintWriter out, JobJournal.Snapshot job, Long durationMillis) {
        if (request.format() == Cli.Format.TEXT) {
            out.printf("Задание %s: %s. Скопировано %d, в ZIP %d, оптимизировано %d, всего %d файлов, исключений %d, байт %d.%n",
                    job.jobId(), job.state(), job.copied(), job.archived(), job.optimized(), job.files(),
                    job.issues() + job.errors(), job.processedBytes());
            out.printf("В работе: %d. В очереди: %d.%n", job.active(), job.queued());
            job.report().ifPresent(path -> out.println("Отчёт: " + path));
            return;
        }
        Map<String, Object> response = summary(request);
        response.put("jobId", job.jobId());
        response.put("outcome", job.state());
        response.put("files", job.files());
        response.put("sourceBytes", job.sourceBytes());
        response.put("issues", job.issues());
        response.put("copied", job.copied());
        response.put("archived", job.archived());
        response.put("optimized", job.optimized());
        response.put("errors", job.errors());
        response.put("processedBytes", job.processedBytes());
        response.put("queued", job.queued());
        response.put("active", job.active());
        response.put("tools", job.tools());
        if (durationMillis != null) {
            response.put("durationMillis", durationMillis);
        }
        job.report().ifPresent(path -> response.put("reportPath", path.toString()));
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

    private static final class ProgressOutput implements Consumer<JobEvent> {
        private final Cli.Request request;
        private final PrintWriter out;
        private final PrintWriter err;
        private long lastProgress;

        private ProgressOutput(Cli.Request request, PrintWriter out, PrintWriter err) {
            this.request = request;
            this.out = out;
            this.err = err;
        }

        @Override
        public synchronized void accept(JobEvent event) {
            if (request.format() == Cli.Format.JSON) {
                return;
            }
            if (request.format() == Cli.Format.TEXT && event instanceof JobEvent.Progress) {
                long now = System.nanoTime();
                if (lastProgress != 0 && now - lastProgress < TimeUnit.MILLISECONDS.toNanos(250)) {
                    return;
                }
                lastProgress = now;
            }
            if (request.format() == Cli.Format.TEXT) {
                switch (event) {
                    case JobEvent.PlanReady ready -> err.printf("Запланировано %d файлов.%n", ready.files());
                    case JobEvent.Started started -> err.printf("В очереди %d файлов.%n", started.queued());
                    case JobEvent.Progress progress -> err.printf("Обработка: %s (%d%%)%n", progress.relativePath(), progress.percent());
                    case JobEvent.Finished finished -> {
                        if (finished.errorCode() != null) {
                            err.printf("%s: %s%n", finished.relativePath(), finished.errorCode());
                        }
                    }
                    case JobEvent.Pausing ignored -> err.println("Ожидание паузы.");
                    case JobEvent.WaitingForMemory ignored -> err.println("Ожидание свободной памяти для обработки изображения.");
                }
                return;
            }

            var data = summary(request);
            data.put("jobId", event.jobId());
            switch (event) {
                case JobEvent.PlanReady ready -> {
                    data.put("event", "plan_ready");
                    data.put("files", ready.files());
                    data.put("sourceBytes", ready.sourceBytes());
                    data.put("requiredBytes", ready.requiredBytes());
                }
                case JobEvent.Started started -> {
                    data.put("event", "job_started");
                    data.put("queued", started.queued());
                }
                case JobEvent.Progress progress -> {
                    data.put("event", "task_progress");
                    data.put("taskId", progress.taskId());
                    data.put("relativePath", progress.relativePath().toString());
                    data.put("stage", progress.stage());
                    data.put("percent", progress.percent());
                    if (progress.bytes() >= 0) {
                        data.put("bytes", progress.bytes());
                        data.put("totalBytes", progress.totalBytes());
                    }
                }
                case JobEvent.Finished finished -> {
                    data.put("event", "task_finished");
                    data.put("taskId", finished.taskId());
                    data.put("relativePath", finished.relativePath().toString());
                    data.put("outcome", finished.outcome());
                    if (finished.errorCode() != null) {
                        data.put("errorCode", finished.errorCode());
                    }
                }
                case JobEvent.Pausing ignored -> data.put("event", "job_pausing");
                case JobEvent.WaitingForMemory ignored -> data.put("event", "job_waiting_for_memory");
            }
            out.println(Json.encode(data));
        }
    }
}
