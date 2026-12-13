package archivecompressor.engine;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorCompletionService;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.function.BiConsumer;

import static java.nio.file.LinkOption.NOFOLLOW_LINKS;

public final class CopyJob {
    private static final int PAGE_SIZE = 64;
    private final ProgressStager stager;
    private final Space space;
    private final Consumer<JobEvent> events;

    @FunctionalInterface
    interface Stager {
        String stage(Path input, ArchivePlan.FileTask file, Path temporary) throws IOException;
    }

    @FunctionalInterface
    private interface ProgressStager {
        String stage(Path input, ArchivePlan.FileTask file, Path temporary, BiConsumer<String, Long> progress) throws IOException;
    }

    @FunctionalInterface
    interface Space {
        long usableBytes(Path stage) throws IOException;
    }

    public static final class Cancellation {
        private final AtomicBoolean stopped = new AtomicBoolean();

        public void stop() {
            stopped.set(true);
        }

        boolean stopped() {
            return stopped.get();
        }
    }

    public CopyJob() {
        this(event -> {});
    }

    public CopyJob(Consumer<JobEvent> events) {
        this(VerifiedCopy::stage, path -> Files.getFileStore(path).getUsableSpace(), events);
    }

    CopyJob(Stager stager, Space space) {
        this((input, file, temporary, progress) -> stager.stage(input, file, temporary), space, event -> {});
    }

    private CopyJob(ProgressStager stager, Space space, Consumer<JobEvent> events) {
        this.stager = stager;
        this.space = space;
        this.events = events;
    }

    public JobJournal.Snapshot start(Path input, Path output, CompressionSettings compression, Parallelism jobs, String version)
            throws IOException, SQLException {
        return start(input, output, compression, jobs, version, new Cancellation());
    }

    public JobJournal.Snapshot start(Path input, Path output, CompressionSettings compression, Parallelism jobs, String version,
                                     Cancellation cancellation) throws IOException, SQLException {
        return start(new ArchivePlanner().analyze(input, output, jobs), compression, jobs, version, cancellation);
    }

    public JobJournal.Snapshot start(ArchivePlan plan, CompressionSettings compression, Parallelism jobs, String version,
                                     Cancellation cancellation) throws IOException, SQLException {
        var current = ArchivePaths.resolve(plan.paths().input(), plan.paths().output());
        if (!current.equals(plan.paths())) {
            throw new IOException("Исходный путь или назначение изменились после анализа.");
        }
        JobWorkspace workspace = JobWorkspace.forDestination(plan.paths().output());
        if (!workspace.destination().equals(plan.paths().output())) {
            throw new IOException("Путь назначения изменился после анализа.");
        }
        requireNewJob(workspace);
        JobJournal.Snapshot result;
        try (var ignored = workspace.lock()) {
            requireNewJob(workspace);
            var tools = NativeTools.inspect(NativeTools.configuredDirectory());
            JobJournal.initialize(workspace, plan, compression, jobs, version, tools);
            var stored = JobJournal.read(workspace);
            events.accept(new JobEvent.PlanReady(stored.jobId(), plan.files().size(), plan.sourceBytes(), plan.requiredBytes()));
            result = executeAndStore(workspace, jobs, cancellation);
        }
        return cleanCompletedWorkspace(workspace, result);
    }

    public JobJournal.Snapshot resume(Path output) throws IOException, SQLException {
        return resume(output, Optional.empty(), new Cancellation());
    }

    public JobJournal.Snapshot resume(Path output, Optional<Parallelism> jobs, Cancellation cancellation)
            throws IOException, SQLException {
        JobWorkspace workspace = JobWorkspace.forDestination(output);
        requireUnfinished(JobJournal.status(output));
        JobJournal.Snapshot result;
        try (var ignored = workspace.lockExisting()) {
            var stored = JobJournal.status(output);
            requireUnfinished(stored);
            result = executeAndStore(workspace, jobs.orElse(stored.jobs()), cancellation);
        }
        return cleanCompletedWorkspace(workspace, result);
    }

    private static void requireNewJob(JobWorkspace workspace) throws IOException, SQLException {
        if (JobHistory.find(workspace).isPresent()) {
            throw new IOException("В назначении уже есть завершённое задание. Выберите другую папку.");
        }
    }

    private static void requireUnfinished(JobJournal.Snapshot snapshot) throws IOException {
        if (JobJournal.completed(snapshot)) {
            throw new IOException("Задание уже завершено.");
        }
    }

    private JobJournal.Snapshot executeAndStore(JobWorkspace workspace, Parallelism jobs, Cancellation cancellation)
            throws IOException, SQLException {
        var result = execute(workspace, jobs, cancellation);
        return JobJournal.completed(result) ? JobHistory.store(workspace, result) : result;
    }

    private static JobJournal.Snapshot cleanCompletedWorkspace(JobWorkspace workspace, JobJournal.Snapshot result)
            throws IOException {
        if (JobJournal.completed(result)) {
            JobHistory.removeWorkspace(workspace);
        }
        return result;
    }

    private JobJournal.Snapshot execute(JobWorkspace workspace, Parallelism jobs, Cancellation cancellation)
            throws IOException, SQLException {
        var stored = JobJournal.read(workspace);
        var roots = ArchivePaths.resolve(stored.input(), stored.output());
        if (!roots.input().equals(stored.input()) || !roots.output().equals(workspace.destination())) {
            throw new IOException("Исходный путь или назначение изменились после планирования.");
        }
        try (var connection = JobJournal.openForExecution(workspace)) {
            var journal = new JournalTasks(connection);
            journal.startRun(jobs);
            Path stage = workspace.serviceDirectory().resolve("pending");
            VerifiedCopy.ensureDirectory(workspace.serviceDirectory(), Path.of("pending"), true);
            for (Path directory : journal.directories()) {
                try {
                    VerifiedCopy.ensureDirectory(roots.output(), directory, true);
                } catch (IOException ex) {
                    journal.issue(directory, ArchivePlan.Reason.DESTINATION_CONFLICT);
                }
            }
            reconcile(journal, roots.output(), stage, "copied");
            reconcile(journal, roots.output(), stage, "publishing");
            reconcile(journal, roots.output(), stage, "optimized");
            reconcile(journal, roots.output(), stage, "publishing_image");
            resetStaging(journal, stage);
            var ready = JobJournal.read(workspace);
            events.accept(new JobEvent.Started(ready.jobId(), ready.queued()));
            String pending = new ZipPass(new ZipJournal(connection), journal, roots, stage, events, stored.jobId())
                    .run(stored.tools().get(NativeTools.Tool.SEVEN_ZIP.key), jobs, cancellation);
            if (pending == null) {
                pending = drain(journal, roots, stage, jobs, cancellation, stored.jobId(),
                        LosslessImage.configured(stored.tools()), NativeTools.jpegProfile(stored.tools()),
                        stored.compression().jpegQuality());
            }
            var latest = JobJournal.read(workspace);
            JobReport.write(workspace, connection, stored.engineVersion());
            journal.state(pending != null ? pending
                    : latest.errors() > 0 || latest.issues() > 0 ? "completed_with_exceptions" : "completed");
        }
        return JobJournal.read(workspace);
    }

    private static void reconcile(JournalTasks journal, Path output, Path stage, String state) throws SQLException {
        boolean publishing = state.startsWith("publishing");
        long after = 0;
        for (var batch = journal.page(state, after, PAGE_SIZE); !batch.isEmpty(); batch = journal.page(state, after, PAGE_SIZE)) {
            for (var task : batch) {
                after = task.ordinal();
                try {
                    Path target = VerifiedCopy.destination(output, task.file().outputPath(), false);
                    if (VerifiedCopy.matches(target, task.outputHash())) {
                        if (publishing) {
                            journal.update(task, state.equals("publishing_image") ? "optimized" : "copied", task.outputHash(), null);
                        }
                    } else if (publishing && !Files.exists(target, NOFOLLOW_LINKS)) {
                        journal.update(task, "queued", null, null);
                    } else {
                        journal.update(task, "failed", task.outputHash(), "output_conflict");
                    }
                } catch (IOException ex) {
                    journal.update(task, "failed", task.outputHash(), errorCode(ex));
                }
                if (publishing) {
                    try {
                        removePart(part(stage, task));
                    } catch (IOException ignored) {
                        // Keep the protected workspace intact if cleanup fails.
                    }
                }
            }
        }
    }

    private String drain(JournalTasks journal, ArchivePaths roots, Path stage, Parallelism jobs, Cancellation cancellation,
                         String jobId, LosslessImage images, JpegCalibration jpegProfile, OptionalInt jpegQuality)
            throws IOException, SQLException {
        int limit = jobs.workers(4L * 1024 * 1024);
        var imageSlots = new Semaphore(jobs.workers(320L * 1024 * 1024));
        int active = 0;
        long reserved = 0;
        boolean pausing = false;
        try (var pool = Executors.newFixedThreadPool(limit)) {
            var results = new ExecutorCompletionService<Staging>(pool);
            while (!cancellation.stopped()) {
                if (!pausing && journal.pauseRequested()) {
                    pausing = true;
                    pausing(journal, jobId);
                }
                while (!pausing && !cancellation.stopped() && active < limit) {
                    if (journal.pauseRequested()) {
                        pausing = true;
                        pausing(journal, jobId);
                        break;
                    }
                    long available = Math.max(0, space.usableBytes(stage) - reserved);
                    var eligible = journal.page("queued", 0, 1, available);
                    if (eligible.isEmpty()) {
                        break;
                    }
                    var task = eligible.getFirst();
                    journal.update(task, "staging", null, null);
                    var claimed = new JournalTasks.Task(task.ordinal(), task.file(), "staging", null);
                    events.accept(new JobEvent.Progress(jobId, task.ordinal(), task.file().relativePath(), "checking_source", 0));
                    boolean useJpegProfile = jpegProfile != null && jpegQuality.orElse(0) == JpegCalibration.QUALITY
                            && task.file().category() == ArchivePlan.Category.JPEG;
                    boolean optimize = (useJpegProfile || images.available(task.file().category()))
                            && task.file().size() <= available / 3;
                    long stagedBytes = optimize ? task.file().size() * 3 : task.file().size();
                    results.submit(() -> prepare(roots, stage, claimed, images, optimize, useJpegProfile ? jpegProfile : null,
                            jpegQuality, imageSlots, stagedBytes, jobId));
                    active++;
                    reserved += stagedBytes;
                }
                if (active == 0) {
                    if (cancellation.stopped()) {
                        break;
                    }
                    if (journal.page("queued", 0, 1).isEmpty()) {
                        return null;
                    }
                    if (!pausing) {
                        pausing(journal, jobId);
                    }
                    return "paused";
                }
                try {
                    var ready = results.poll(100, TimeUnit.MILLISECONDS);
                    if (ready != null && !cancellation.stopped()) {
                        Staging result = ready.get();
                        active--;
                        reserved -= result.reservedBytes();
                        boolean insufficientSpace = result.error() != null
                                && !(result.error() instanceof VerifiedCopy.CopyFailure)
                                && space.usableBytes(stage) < result.task().file().size();
                        if (insufficientSpace) {
                            removePart(part(stage, result.task()));
                            journal.update(result.task(), "queued", null, null);
                            if (!pausing) {
                                pausing = true;
                                pausing(journal, jobId);
                            }
                        } else {
                            publish(journal, roots, stage, result, jobId);
                        }
                    }
                } catch (InterruptedException ex) {
                    cancellation.stop();
                    Thread.currentThread().interrupt();
                } catch (ExecutionException ex) {
                    throw new IOException("Сбой исполнителя.", ex.getCause());
                }
            }
            pool.shutdownNow();
        }
        resetStaging(journal, stage);
        return "stopped";
    }

    private void pausing(JournalTasks journal, String jobId) throws SQLException {
        journal.state("pausing");
        events.accept(new JobEvent.Pausing(jobId));
    }


    private static void resetStaging(JournalTasks journal, Path stage) throws IOException, SQLException {
        for (var batch = journal.page("staging", 0, PAGE_SIZE); !batch.isEmpty(); batch = journal.page("staging", 0, PAGE_SIZE)) {
            for (var task : batch) {
                removePart(part(stage, task));
                removePart(LosslessImage.candidatePath(part(stage, task)));
                if (task.file().category() == ArchivePlan.Category.JPEG || task.file().category() == ArchivePlan.Category.PNG) {
                    removePart(LosslessImage.sourcePath(part(stage, task), task.file().category() == ArchivePlan.Category.JPEG));
                }
                journal.update(task, "queued", null, null);
            }
        }
    }

    private Staging prepare(ArchivePaths roots, Path stage, JournalTasks.Task task, LosslessImage images,
                            boolean optimize, JpegCalibration jpegProfile, OptionalInt jpegQuality,
                            Semaphore imageSlots, long reservedBytes, String jobId) {
        Path temporary = part(stage, task);
        try {
            VerifiedCopy.requireDirectory(stage);
            removePart(temporary);
            Path target = VerifiedCopy.destination(roots.output(), task.file().outputPath(), false);
            if (Files.exists(target, NOFOLLOW_LINKS)) {
                throw new VerifiedCopy.CopyFailure("output_conflict", target);
            }
            String note = null;
            boolean jpeg = task.file().category() == ArchivePlan.Category.JPEG;
            if (jpeg || task.file().category() == ArchivePlan.Category.PNG) {
                if (optimize) {
                    try {
                        imageSlots.acquire();
                    } catch (InterruptedException ex) {
                        Thread.currentThread().interrupt();
                        throw new InterruptedIOException("Обработка изображения прервана.");
                    }
                    try {
                        events.accept(new JobEvent.Progress(jobId, task.ordinal(), task.file().relativePath(), "optimizing_image", 0));
                        LosslessImage.Result lossless = null;
                        if (images.available(task.file().category())) {
                            try {
                                lossless = images.prepare(roots.input(), task.file(), temporary, jpeg);
                            } catch (InterruptedIOException ex) {
                                throw ex;
                            } catch (IOException ex) {
                                note = ex instanceof VerifiedCopy.CopyFailure ? errorCode(ex) : "image_io_error";
                                removePart(temporary);
                            }
                        }
                        if (jpeg && jpegQuality.isPresent()) {
                            note = jpegQuality.getAsInt() == JpegCalibration.QUALITY
                                    ? "jpeg_profile_unavailable" : "jpeg_quality_uncalibrated";
                            if (jpegProfile != null) {
                                try {
                                    var result = jpegProfile.prepare(roots.input(), task.file(), temporary,
                                            lossless == null ? task.file().size() : lossless.bytes());
                                    if (result.isPresent()) {
                                        return new Staging(task, result.get().hash(), result.get().bytes(), reservedBytes, true,
                                                "jpegli_verified", null);
                                    }
                                    note = "jpeg_quality_rejected";
                                } catch (InterruptedIOException ex) {
                                    throw ex;
                                } catch (IOException ex) {
                                    note = ex instanceof VerifiedCopy.CopyFailure ? errorCode(ex) : "jpeg_profile_failed";
                                }
                            }
                        }
                        if (lossless != null) {
                            return new Staging(task, lossless.hash(), lossless.bytes(), reservedBytes, true, note, null);
                        }
                    } finally {
                        imageSlots.release();
                    }
                } else {
                    note = jpegProfile != null || images.available(task.file().category())
                            ? "image_insufficient_temporary_space" : "image_tool_unavailable";
                }
            }
            return new Staging(task, stager.stage(roots.input(), task.file(), temporary, taskProgress(jobId, task)), task.file().size(),
                    reservedBytes, false, note, null);
        } catch (IOException ex) {
            return new Staging(task, null, 0, reservedBytes, false, null, ex);
        }
    }

    private BiConsumer<String, Long> taskProgress(String jobId, JournalTasks.Task task) {
        return new BiConsumer<>() {
            private String lastStage;
            private long lastTime;

            @Override
            public void accept(String stage, Long bytes) {
                long now = System.nanoTime();
                long total = task.file().size();
                if (!stage.equals(lastStage) || now - lastTime >= 250_000_000) {
                    int percent = total == 0 ? 100 : (int) Math.min(100, bytes * 100.0 / total);
                    events.accept(new JobEvent.Progress(jobId, task.ordinal(), task.file().relativePath(), stage, percent, bytes, total));
                    lastStage = stage;
                    lastTime = now;
                }
            }
        };
    }

    private void publish(JournalTasks journal, ArchivePaths roots, Path stage, Staging result, String jobId) throws SQLException {
        var current = result.task();
        Path temporary = part(stage, current);
        try {
            if (result.error() != null) {
                throw result.error();
            }
            Path target = VerifiedCopy.destination(roots.output(), current.file().outputPath(), false);
            events.accept(new JobEvent.Progress(jobId, current.ordinal(), current.file().relativePath(), "verified", 100));
            String publishing = result.optimized() ? "publishing_image" : "publishing";
            String completed = result.optimized() ? "optimized" : "copied";
            journal.update(current, publishing, result.hash(), result.note(), result.bytes());
            current = new JournalTasks.Task(current.ordinal(), current.file(), publishing, result.hash());
            VerifiedCopy.publish(temporary, target);
            journal.update(current, completed, result.hash(), null);
            events.accept(new JobEvent.Finished(jobId, current.ordinal(), current.file().relativePath(), completed, result.note()));
        } catch (IOException ex) {
            String code = errorCode(ex);
            journal.update(current, "failed", current.outputHash(), code);
            events.accept(new JobEvent.Finished(jobId, current.ordinal(), current.file().relativePath(), "failed", code));
            try {
                removePart(temporary);
            } catch (IOException ignored) {
                // A failed cleanup can be retried from the workspace.
            }
        }
    }

    private record Staging(JournalTasks.Task task, String hash, long bytes, long reservedBytes, boolean optimized,
                           String note, IOException error) {}

    private static Path part(Path stage, JournalTasks.Task task) {
        return stage.resolve(task.ordinal() + ".part");
    }

    private static void removePart(Path part) throws IOException {
        VerifiedCopy.requireDirectory(part.getParent());
        Files.deleteIfExists(part);
    }

    private static String errorCode(IOException error) {
        return error instanceof VerifiedCopy.CopyFailure copy ? copy.code : "io_error";
    }
}
