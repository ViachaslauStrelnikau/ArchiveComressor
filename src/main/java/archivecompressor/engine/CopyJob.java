package archivecompressor.engine;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.util.Optional;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorCompletionService;
import java.util.concurrent.Executors;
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
    private final Publisher publisher;
    private final java.util.function.IntToLongFunction retryDelay;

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

    @FunctionalInterface
    interface Publisher {
        void publish(Path temporary, Path output, boolean overwrite) throws IOException;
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
        this(events, false);
    }

    public CopyJob(Consumer<JobEvent> events, boolean verifyOutput) {
        this(VerifiedCopy::stage, path -> Files.getFileStore(path).getUsableSpace(), events, verifyOutput);
    }

    CopyJob(Stager stager, Space space) {
        this((input, file, temporary, progress) -> stager.stage(input, file, temporary), space, event -> {}, false);
    }

    CopyJob(Stager stager, Space space, Consumer<JobEvent> events) {
        this((input, file, temporary, progress) -> stager.stage(input, file, temporary), space, events, false);
    }

    CopyJob(Stager stager, Space space, Consumer<JobEvent> events, Publisher publisher) {
        this((input, file, temporary, progress) -> stager.stage(input, file, temporary), space, events, false, publisher);
    }

    CopyJob(Stager stager, Space space, Consumer<JobEvent> events, Publisher publisher,
            java.util.function.IntToLongFunction retryDelay) {
        this((input, file, temporary, progress) -> stager.stage(input, file, temporary), space, events, false, publisher, retryDelay);
    }

    private final boolean verifyOutput;

    private CopyJob(ProgressStager stager, Space space, Consumer<JobEvent> events, boolean verifyOutput) {
        this(stager, space, events, verifyOutput, VerifiedCopy::publish);
    }

    private CopyJob(ProgressStager stager, Space space, Consumer<JobEvent> events, boolean verifyOutput, Publisher publisher) {
        this(stager, space, events, verifyOutput, publisher, TransientIoRetry::delayMillis);
    }

    private CopyJob(ProgressStager stager, Space space, Consumer<JobEvent> events, boolean verifyOutput, Publisher publisher,
                    java.util.function.IntToLongFunction retryDelay) {
        this.stager = stager;
        this.space = space;
        this.events = events;
        this.verifyOutput = verifyOutput;
        this.publisher = publisher;
        this.retryDelay = retryDelay;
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
        return start(plan, compression, jobs, version, cancellation, DestinationMode.EMPTY);
    }

    public JobJournal.Snapshot start(ArchivePlan plan, CompressionSettings compression, Parallelism jobs, String version,
                                     Cancellation cancellation, DestinationMode destinationMode) throws IOException, SQLException {
        var current = ArchivePaths.resolve(plan.paths().input(), plan.paths().output());
        if (!current.equals(plan.paths())) {
            throw new IOException("Исходный путь или назначение изменились после анализа.");
        }
        JobWorkspace workspace = JobWorkspace.forDestination(plan.paths().output());
        if (!workspace.destination().equals(plan.paths().output())) {
            throw new IOException("Путь назначения изменился после анализа.");
        }
        try (var lifecycle = JobHistory.lock(workspace, current)) {
            retireCompletedWorkspace(workspace);
            JobJournal.Snapshot result;
            try (var ignored = workspace.lock()) {
                if (!ArchivePaths.resolve(current.input(), current.output()).equals(current)) {
                    throw new IOException("Исходный путь или назначение изменились после анализа.");
                }
                var tools = NativeTools.inspect(NativeTools.configuredDirectory());
                JobJournal.initialize(workspace, plan, compression, jobs, version, tools, destinationMode);
                var stored = JobJournal.read(workspace);
                events.accept(new JobEvent.PlanReady(stored.jobId(), plan.files().size(), plan.sourceBytes(), plan.requiredBytes()));
                result = executeAndStore(workspace, jobs, cancellation);
            }
            return cleanCompletedWorkspace(workspace, result);
        }
    }

    public JobJournal.Snapshot resume(Path output) throws IOException, SQLException {
        return resume(output, Optional.empty(), new Cancellation());
    }

    public JobJournal.Snapshot resume(Path output, Optional<Parallelism> jobs, Cancellation cancellation)
            throws IOException, SQLException {
        JobWorkspace workspace = JobWorkspace.forDestination(output);
        var observed = JobJournal.status(output);
        requireUnfinished(observed);
        try (var lifecycle = JobHistory.lock(workspace, new ArchivePaths(observed.input(), observed.output()))) {
            JobJournal.Snapshot result;
            try (var ignored = workspace.lockExisting()) {
                var stored = JobJournal.status(output);
                requireUnfinished(stored);
                result = executeAndStore(workspace, jobs.orElse(stored.jobs()), cancellation);
            }
            return cleanCompletedWorkspace(workspace, result);
        }
    }

    private static void retireCompletedWorkspace(JobWorkspace workspace) throws IOException, SQLException {
        if (Files.exists(workspace.journal(), NOFOLLOW_LINKS) && JobJournal.completed(JobJournal.read(workspace))) {
            try (var ignored = workspace.lockExisting()) {
                var previous = JobJournal.read(workspace);
                if (!JobJournal.completed(previous)) {
                    return;
                }
                JobHistory.store(workspace, previous);
            }
            JobHistory.removeWorkspace(workspace);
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
            boolean overwrite = JobJournal.overwriteExisting(connection);
            var journal = new JournalTasks(connection);
            journal.startRun(jobs);
            OutputVerification.clear(connection);
            Path stage = workspace.serviceDirectory().resolve("pending");
            VerifiedCopy.ensureDirectory(workspace.serviceDirectory(), Path.of("pending"), true);
            for (Path directory : journal.directories()) {
                try {
                    VerifiedCopy.ensureDirectory(roots.output(), directory, true);
                } catch (IOException ex) {
                    journal.issue(directory, ArchivePlan.Reason.DESTINATION_CONFLICT);
                }
            }
            reconcile(journal, roots.output(), stage, "copied", overwrite);
            reconcile(journal, roots.output(), stage, "publishing", overwrite);
            reconcile(journal, roots.output(), stage, "optimized", overwrite);
            reconcile(journal, roots.output(), stage, "publishing_image", overwrite);
            resetStaging(journal, stage);
            var ready = JobJournal.read(workspace);
            events.accept(new JobEvent.Started(ready.jobId(), ready.queued()));
            String pending = new ZipPass(new ZipJournal(connection), journal, roots, stage, events, stored.jobId(), overwrite, publisher, retryDelay)
                    .run(stored.tools().get(NativeTools.Tool.SEVEN_ZIP.key), jobs, cancellation);
            if (pending == null) {
                pending = drain(journal, roots, stage, jobs, cancellation, stored.jobId(),
                        LosslessImage.configured(stored.tools()), NativeTools.jpegProfile(stored.tools()),
                        stored.compression(), stored.profileVersion(), NativeTools.videoAvailable(stored.tools()),
                        stored.compression().compressImages() && stored.compression().jpegQuality().isPresent()
                                && NativeTools.jpeg2000Available(stored.tools()), overwrite);
            }
            if (pending == null && verifyOutput) {
                pending = OutputVerification.check(connection, roots.output(), journal, cancellation);
                if (pending != null) {
                    OutputVerification.clear(connection);
                }
            }
            var latest = JobJournal.read(workspace);
            JobReport.write(workspace, connection, stored.engineVersion());
            journal.state(pending != null ? pending
                    : latest.errors() > 0 || latest.issues() > 0 ? "completed_with_exceptions" : "completed");
        }
        return JobJournal.read(workspace);
    }

    private static void reconcile(JournalTasks journal, Path output, Path stage, String state, boolean overwrite)
            throws SQLException {
        boolean publishing = state.startsWith("publishing");
        long after = 0;
        for (var batch = journal.page(state, after, PAGE_SIZE); !batch.isEmpty(); batch = journal.page(state, after, PAGE_SIZE)) {
            for (var task : batch) {
                after = task.ordinal();
                try {
                    boolean optimized = state.equals("optimized") || state.equals("publishing_image");
                    Path target = VerifiedCopy.destination(output, task.publicationPath(optimized), false);
                    if (VerifiedCopy.matches(target, task.outputHash(), journal.streamHash(task.ordinal()))) {
                        if (publishing) {
                            journal.update(task, state.equals("publishing_image") ? "optimized" : "copied", task.outputHash(), null);
                        }
                    } else if (publishing && (!Files.exists(target, NOFOLLOW_LINKS)
                            || overwrite && VerifiedCopy.matches(part(stage, task), task.outputHash(), journal.streamHash(task.ordinal())))) {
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
                         String jobId, LosslessImage images, JpegCalibration jpegProfile, CompressionSettings compression,
                         int profileVersion, boolean videoAvailable, boolean jp2Available, boolean overwrite)
            throws IOException, SQLException {
        int limit = jobs.workers(4L * 1024 * 1024);
        var imageMemory = ImageMemoryBudget.system();
        int active = 0;
        long reserved = 0;
        long pendingImageOrdinal = 0;
        ImageWork pendingImage = null;
        boolean waitingForMemory = false;
        boolean pausing = false;
        int videoBatchLimit = 0;
        int videoCpu = Parallelism.videoThreads(Runtime.getRuntime().availableProcessors());
        var os = java.lang.management.ManagementFactory.getOperatingSystemMXBean();
        var memory = os instanceof com.sun.management.OperatingSystemMXBean nativeOs ? nativeOs : null;
        long checkedVideoOrdinal = 0;
        boolean shareVideo = false;
        var sourceRetries = new java.util.HashMap<Long, Integer>();
        var transientRetries = new java.util.HashMap<Long, Integer>();
        var retryAfter = new java.util.HashMap<Long, Long>();
        try (var pool = Executors.newFixedThreadPool(limit)) {
            var results = new ExecutorCompletionService<Staging>(pool);
            while (!cancellation.stopped()) {
                boolean memoryBlocked = false;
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
                    JournalTasks.Task task = null;
                    long after = 0;
                    for (var batch = journal.page("queued", after, PAGE_SIZE, available); !batch.isEmpty();
                         batch = journal.page("queued", after, PAGE_SIZE, available)) {
                        for (var candidate : batch) {
                            after = candidate.ordinal();
                            Long deadline = retryAfter.get(after);
                            if (deadline == null || System.nanoTime() - deadline >= 0) {
                                task = candidate;
                                break;
                            }
                        }
                        if (task != null) break;
                    }
                    if (task == null) {
                        break;
                    }
                    try {
                        task = journal.refresh(roots.input(), task);
                    } catch (IOException ex) {
                        if (scheduleRetry(task, ex, transientRetries, retryAfter, jobId)) continue;
                        journal.update(task, "failed", null, errorCode(ex));
                        events.accept(new JobEvent.Finished(jobId, task.ordinal(), task.file().relativePath(), "failed", errorCode(ex)));
                        continue;
                    }
                    if (task.file().size() > available) {
                        continue;
                    }
                    String videoCopyReason = videoCopyReason(task.file(), compression.videoQuality(), videoAvailable,
                            available / 3);
                    if (MovOutputs.isMov(task.file().relativePath()) && task.movOutput() == null
                            && compression.videoQuality() != CompressionSettings.VideoQuality.ORIGINAL) {
                        videoCopyReason = "video_unsupported_container";
                    }
                    boolean encodeVideo = task.file().category() == ArchivePlan.Category.VIDEO
                            && compression.videoQuality() != CompressionSettings.VideoQuality.ORIGINAL && videoCopyReason == null;
                    if (active > 0 && (encodeVideo != (videoBatchLimit > 0) || encodeVideo && active >= videoBatchLimit)) {
                        break;
                    }
                    if (encodeVideo) {
                        int slots = Parallelism.videoSlots(limit, videoCpu, memory == null ? 0 : memory.getFreeMemorySize());
                        if (slots == 2 && checkedVideoOrdinal != task.ordinal()) {
                            shareVideo = canShareVideo(roots, stage, task.file());
                            checkedVideoOrdinal = task.ordinal();
                        }
                        boolean canShare = slots == 2 && shareVideo;
                        if (active > 0 && !canShare) {
                            break;
                        }
                        if (active == 0) {
                            videoBatchLimit = canShare ? 2 : 1;
                        }
                    }
                    boolean useJpegProfile = compression.compressImages() && jpegProfile != null && compression.jpegQuality().isPresent()
                            && task.file().category() == ArchivePlan.Category.JPEG;
                    boolean wantsJp2 = compression.compressImages() && compression.jpegQuality().isPresent()
                            && Jpeg2000Outputs.isJp2(task.file().relativePath()) && task.movOutput() != null;
                    boolean convertJp2 = false;
                    String jp2Reason = null;
                    long jp2Reservation = 0;
                    Jpeg2000Info.Image jp2Info = null;
                    if (wantsJp2) {
                        if (!jp2Available || jpegProfile == null) {
                            jp2Reason = "jp2_tool_unavailable";
                        } else {
                            try {
                                jp2Info = Jpeg2000Info.inspect(VerifiedCopy.destination(roots.input(), task.file().relativePath(), false));
                                jp2Reservation = Jpeg2000Info.reservationBytes(jp2Info, task.file().size());
                                if (jp2Reservation <= available) convertJp2 = true;
                                else jp2Reason = "jp2_insufficient_space";
                            } catch (IOException ex) {
                                if (scheduleRetry(task, ex, transientRetries, retryAfter, jobId)) continue;
                                jp2Reason = errorCode(ex);
                            } catch (ArithmeticException ex) {
                                jp2Reason = "jp2_insufficient_space";
                            }
                        }
                    }
                    boolean optimize = compression.compressImages() && (useJpegProfile || images.available(task.file().category()))
                            && task.file().size() <= available / 3;
                    ImageWork image = null;
                    if (convertJp2) {
                        image = new ImageWork(ImageMemoryBudget.Cost.forImage(jp2Info.pixels(), true, true), null);
                        if (!imageMemory.tryReserve(image.cost())) {
                            if (active > 0) { memoryBlocked = true; break; }
                            convertJp2 = false;
                            image = null;
                            jp2Reason = "jp2_insufficient_memory";
                        }
                    } else if (optimize) {
                        if (pendingImageOrdinal != task.ordinal()) {
                            pendingImage = imageWork(roots.input(), task.file(), useJpegProfile);
                            pendingImageOrdinal = task.ordinal();
                        }
                        image = pendingImage;
                        if (image.cost() != null && !imageMemory.tryReserve(image.cost())) {
                            memoryBlocked = true;
                            break;
                        }
                    }
                    journal.update(task, "staging", null, null);
                    var claimed = task.withState("staging", null);
                    var imageWork = image;
                    long stagedBytes = convertJp2 ? jp2Reservation : encodeVideo || imageWork != null && imageWork.cost() != null
                            ? task.file().size() * 3 : task.file().size();
                    int taskVideoCpu = encodeVideo ? videoCpu / videoBatchLimit : 0;
                    String copyReason = videoCopyReason;
                    String imageCopyReason = jp2Reason;
                    boolean convertJpeg2000 = convertJp2;
                    Jpeg2000Info.Image expectedJp2 = jp2Info;
                    results.submit(() -> prepare(roots, stage, claimed, images, imageWork, useJpegProfile ? jpegProfile : null,
                            compression, stagedBytes, jobId, overwrite, encodeVideo, copyReason, taskVideoCpu, profileVersion,
                            convertJpeg2000, imageCopyReason, expectedJp2));
                    active++;
                    reserved += stagedBytes;
                    waitingForMemory = false;
                }
                if (active == 0) {
                    if (cancellation.stopped()) {
                        break;
                    }
                    if (journal.page("queued", 0, 1).isEmpty()) {
                        return null;
                    }
                    if (!pausing && retryAfter.values().stream().anyMatch(deadline -> System.nanoTime() - deadline < 0)) {
                        try { Thread.sleep(100); }
                        catch (InterruptedException ex) { cancellation.stop(); Thread.currentThread().interrupt(); }
                        continue;
                    }
                    if (memoryBlocked && !pausing) {
                        if (!waitingForMemory) {
                            events.accept(new JobEvent.WaitingForMemory(jobId));
                            waitingForMemory = true;
                        }
                        try {
                            Thread.sleep(250);
                        } catch (InterruptedException ex) {
                            cancellation.stop();
                            Thread.currentThread().interrupt();
                        }
                        continue;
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
                        if (active == 0) {
                            videoBatchLimit = 0;
                        }
                        if (result.memoryCost() != null) {
                            imageMemory.release(result.memoryCost());
                        }
                        reserved -= result.reservedBytes();
                        if (result.optimized()) {
                            try {
                                if (ArchivePlanner.hasAlternateStreams(
                                        VerifiedCopy.destination(roots.input(), result.task().file().relativePath(), false))) {
                                    removePart(part(stage, result.task()));
                                    journal.update(result.task(), "queued", null, null);
                                    pendingImageOrdinal = 0;
                                    continue;
                                }
                            } catch (IOException ex) {
                                result = new Staging(result.task(), null, 0, result.reservedBytes(), result.memoryCost(),
                                        false, null, ex);
                            }
                        }
                        if (result.error() instanceof VerifiedCopy.CopyFailure failure
                                && failure.code.equals("source_changed")
                                && sourceRetries.merge(result.task().ordinal(), 1, Integer::sum) <= 2) {
                            removePart(part(stage, result.task()));
                            journal.update(result.task(), "queued", null, null);
                            pendingImageOrdinal = 0;
                            continue;
                        }
                        if (result.error() != null && scheduleRetry(result.task(), result.error(), transientRetries, retryAfter, jobId)) {
                            removePart(part(stage, result.task()));
                            journal.update(result.task(), "queued", null, null);
                            pendingImageOrdinal = 0;
                            continue;
                        }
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
                            publish(journal, roots, stage, result, jobId, overwrite, transientRetries, retryAfter);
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

    private boolean scheduleRetry(JournalTasks.Task task, IOException error,
                                  java.util.Map<Long, Integer> attempts, java.util.Map<Long, Long> deadlines,
                                  String jobId) {
        if (!TransientIoRetry.isTransient(error)) return false;
        int failures = attempts.merge(task.ordinal(), 1, Integer::sum);
        if (failures >= TransientIoRetry.MAX_ATTEMPTS) {
            deadlines.remove(task.ordinal());
            return false;
        }
        long delay = retryDelay.applyAsLong(failures);
        deadlines.put(task.ordinal(), System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(delay));
        events.accept(new JobEvent.Progress(jobId, task.ordinal(), task.file().relativePath(), "retry_wait", 0));
        return true;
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

    private record ImageWork(ImageMemoryBudget.Cost cost, String error) {}

    private static ImageWork imageWork(Path input, ArchivePlan.FileTask file, boolean checksQuality) {
        try {
            Path source = VerifiedCopy.destination(input, file.relativePath(), false);
            if (!Files.isRegularFile(source, NOFOLLOW_LINKS)) {
                return new ImageWork(null, "image_header_unavailable");
            }
            boolean jpeg = file.category() == ArchivePlan.Category.JPEG;
            long pixels = LosslessImage.pixelCount(source, jpeg);
            return new ImageWork(ImageMemoryBudget.Cost.forImage(pixels, jpeg, checksQuality), null);
        } catch (IOException ex) {
            return new ImageWork(null, ex instanceof VerifiedCopy.CopyFailure ? errorCode(ex) : "image_header_unavailable");
        }
    }

    private static boolean canShareVideo(ArchivePaths roots, Path work, ArchivePlan.FileTask file) throws IOException {
        try {
            var probe = NativeTools.configuredDirectory().resolve(NativeTools.Tool.FFPROBE.executable);
            var input = VerifiedCopy.destination(roots.input(), file.relativePath(), false);
            return VideoProbe.inspect(probe, input, work)
                    .filter(stream -> (long) stream.width() * stream.height() <= 1920L * 1080)
                    .isPresent();
        } catch (InterruptedIOException ex) {
            throw ex;
        } catch (IOException ex) {
            return false;
        }
    }

    static String videoCopyReason(ArchivePlan.FileTask file, CompressionSettings.VideoQuality profile, boolean tools,
                                  long availableForSource) {
        if (file.category() != ArchivePlan.Category.VIDEO || profile == CompressionSettings.VideoQuality.ORIGINAL) {
            return null;
        }
        if (!VideoProbe.supportedName(file.relativePath())) {
            return "video_unsupported_container";
        }
        if (!tools) {
            return "video_tool_unavailable";
        }
        return file.size() > availableForSource ? "video_insufficient_temporary_space" : null;
    }

    private Staging prepare(ArchivePaths roots, Path stage, JournalTasks.Task task, LosslessImage images,
                            ImageWork image, JpegCalibration jpegProfile, CompressionSettings compression,
                            long reservedBytes, String jobId, boolean overwrite, boolean encodeVideo, String videoCopyReason, int videoCpu, int profileVersion,
                            boolean convertJp2, String jp2Reason, Jpeg2000Info.Image expectedJp2) {
        Path temporary = part(stage, task);
        var memoryCost = image == null ? null : image.cost();
        try {
            VerifiedCopy.requireDirectory(stage);
            removePart(temporary);
            Path original = VerifiedCopy.destination(roots.input(), task.file().relativePath(), false);
            if (ArchivePlanner.hasAlternateStreams(original)) {
                Path target = VerifiedCopy.destination(roots.output(), task.file().outputPath(), false);
                VerifiedCopy.requirePublishTarget(target, overwrite);
                return new Staging(task, stager.stage(roots.input(), task.file(), temporary, taskProgress(jobId, task)),
                        task.file().size(), reservedBytes, memoryCost, false, "alternate_stream_copy", null);
            }
            String note = jp2Reason == null ? videoCopyReason : jp2Reason;
            if (convertJp2) {
                try {
                    Path target = VerifiedCopy.destination(roots.output(), task.publicationPath(true), false);
                    VerifiedCopy.requirePublishTarget(target, false);
                    events.accept(new JobEvent.Progress(jobId, task.ordinal(), task.file().relativePath(), "jp2_convert", 0));
                    var result = Jpeg2000Conversion.prepare(NativeTools.configuredDirectory(), roots.input(), task.file(),
                            temporary, compression.jpegQuality().orElseThrow(), compression.jpegProgressive(), expectedJp2);
                    if (result.candidate() != null) {
                        var candidate = result.candidate();
                        return new Staging(task, candidate.sha256(), candidate.bytes(), reservedBytes, memoryCost, true,
                                result.reason(), null);
                    }
                    note = result.reason();
                } catch (InterruptedIOException ex) {
                    throw ex;
                } catch (IOException ex) {
                    if (TransientIoRetry.isTransient(ex)) throw ex;
                    note = ex instanceof VerifiedCopy.CopyFailure ? errorCode(ex) : "jp2_processing_failed";
                    removePart(temporary);
                }
            }
            if (encodeVideo) {
                try {
                    Path target = VerifiedCopy.destination(roots.output(), task.publicationPath(true), false);
                    VerifiedCopy.requirePublishTarget(target, overwrite && task.movOutput() == null);
                    var result = VideoCalibration.prepare(NativeTools.configuredDirectory(), roots.input(), task.file(),
                            temporary, compression.videoQuality(), videoCpu, profileVersion < 2,
                            profileVersion < 3 ? 90 : VideoQualityGate.MIN_VMAF, stageName -> events.accept(
                                    new JobEvent.Progress(jobId, task.ordinal(), task.file().relativePath(), stageName, 0)));
                    if (result.isPresent()) {
                        var candidate = result.orElseThrow();
                        String verified = compression.videoQuality() == CompressionSettings.VideoQuality.FAST
                                ? "video_hevc_fast" : "video_hevc_verified";
                        return new Staging(task, candidate.sha256(), candidate.bytes(), reservedBytes, null, true,
                                verified, null);
                    }
                    note = "video_candidate_rejected";
                } catch (InterruptedIOException ex) {
                    throw ex;
                } catch (IOException ex) {
                    if (TransientIoRetry.isTransient(ex)) throw ex;
                    note = ex instanceof VerifiedCopy.CopyFailure ? errorCode(ex) : "video_processing_failed";
                    removePart(temporary);
                }
            }
            Path target = VerifiedCopy.destination(roots.output(), task.file().outputPath(), false);
            VerifiedCopy.requirePublishTarget(target, overwrite);
            boolean jpeg = task.file().category() == ArchivePlan.Category.JPEG;
            if (compression.compressImages() && (jpeg || task.file().category() == ArchivePlan.Category.PNG)) {
                if (memoryCost != null) {
                    Consumer<String> stageChanged = name -> events.accept(
                            new JobEvent.Progress(jobId, task.ordinal(), task.file().relativePath(), name, 0));
                    var jpegQuality = compression.jpegQuality();
                    boolean progressive = compression.jpegProgressive();
                    if (jpeg && jpegQuality.isPresent()) {
                        note = "jpeg_profile_unavailable";
                        if (jpegProfile != null) {
                            try {
                                var result = jpegProfile.prepare(roots.input(), task.file(), temporary, jpegQuality.getAsInt(),
                                        progressive, stageChanged);
                                if (result.isPresent()) {
                                    return new Staging(task, result.get().hash(), result.get().bytes(), reservedBytes, memoryCost, true,
                                            "jpegli_encoded", null);
                                }
                                note = "jpeg_quality_rejected";
                            } catch (InterruptedIOException ex) {
                                throw ex;
                            } catch (IOException ex) {
                                if (TransientIoRetry.isTransient(ex)) throw ex;
                                note = ex instanceof VerifiedCopy.CopyFailure ? errorCode(ex) : "jpeg_profile_failed";
                            }
                        }
                    }
                    if (jpeg && jpegQuality.isPresent()) {
                        return new Staging(task, stager.stage(roots.input(), task.file(), temporary, taskProgress(jobId, task)),
                                task.file().size(), reservedBytes, memoryCost, false, note, null);
                    }
                    if (images.available(task.file().category())) {
                        try {
                            var lossless = images.prepare(roots.input(), task.file(), temporary, jpeg, progressive, stageChanged);
                            return new Staging(task, lossless.hash(), lossless.bytes(), reservedBytes, memoryCost, true, note, null);
                        } catch (InterruptedIOException ex) {
                            throw ex;
                        } catch (IOException ex) {
                            if (TransientIoRetry.isTransient(ex)) throw ex;
                            note = ex instanceof VerifiedCopy.CopyFailure ? errorCode(ex) : "image_io_error";
                            removePart(temporary);
                        }
                    }
                } else if (image != null) {
                    note = image.error();
                } else {
                    note = jpegProfile != null || images.available(task.file().category())
                            ? "image_insufficient_temporary_space" : "image_tool_unavailable";
                }
            }
            return new Staging(task, stager.stage(roots.input(), task.file(), temporary, taskProgress(jobId, task)), task.file().size(),
                    reservedBytes, memoryCost, false, note, null);
        } catch (IOException ex) {
            return new Staging(task, null, 0, reservedBytes, memoryCost, false, null, ex);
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

    private void publish(JournalTasks journal, ArchivePaths roots, Path stage, Staging result, String jobId, boolean overwrite,
                         java.util.Map<Long, Integer> transientRetries, java.util.Map<Long, Long> retryAfter)
            throws SQLException {
        var current = result.task();
        Path temporary = part(stage, current);
        try {
            if (result.error() != null) {
                throw result.error();
            }
            Path target = VerifiedCopy.destination(roots.output(), current.publicationPath(result.optimized()), false);
            boolean replace = overwrite && !(result.optimized() && current.movOutput() != null);
            events.accept(new JobEvent.Progress(jobId, current.ordinal(), current.file().relativePath(), "verified", 100));
            String publishing = result.optimized() ? "publishing_image" : "publishing";
            String completed = result.optimized() ? "optimized" : "copied";
            if (result.optimized() && ArchivePlanner.hasAlternateStreams(
                    VerifiedCopy.destination(roots.input(), current.file().relativePath(), false))) {
                throw new VerifiedCopy.CopyFailure("source_changed", current.file().relativePath());
            }
            String stagedStreams = VerifiedCopy.streamHash(temporary);
            if (!stagedStreams.equals(VerifiedCopy.streamHash(
                    VerifiedCopy.destination(roots.input(), current.file().relativePath(), false)))) {
                throw new VerifiedCopy.CopyFailure("source_changed", current.file().relativePath());
            }
            journal.setStreamHash(current.ordinal(), stagedStreams);
            journal.update(current, publishing, result.hash(), result.note(), result.bytes());
            current = current.withState(publishing, result.hash());
            publisher.publish(temporary, target, replace);
            journal.update(current, completed, result.hash(), null);
            events.accept(new JobEvent.Finished(jobId, current.ordinal(), current.file().relativePath(), completed, result.note()));
        } catch (IOException ex) {
            if (TransientIoRetry.isTransient(ex)) {
                boolean safeToRetry = current.state().equals("staging");
                if (!safeToRetry) {
                    try {
                        Path target = VerifiedCopy.destination(roots.output(), current.publicationPath(result.optimized()), false);
                        if (VerifiedCopy.matches(target, result.hash(), journal.streamHash(current.ordinal()))) {
                            String completed = result.optimized() ? "optimized" : "copied";
                            journal.update(current, completed, result.hash(), null);
                            events.accept(new JobEvent.Finished(jobId, current.ordinal(), current.file().relativePath(), completed, result.note()));
                            return;
                        }
                        safeToRetry = Files.notExists(target, NOFOLLOW_LINKS);
                    } catch (IOException ignored) {
                        // The publication state is uncertain; preserve the target for recovery.
                    }
                }
                if (safeToRetry && scheduleRetry(current, ex, transientRetries, retryAfter, jobId)) {
                    journal.update(current, "queued", null, null);
                    try { removePart(temporary); } catch (IOException ignored) { }
                    return;
                }
            }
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

    private record Staging(JournalTasks.Task task, String hash, long bytes, long reservedBytes,
                           ImageMemoryBudget.Cost memoryCost, boolean optimized,
                           String note, IOException error) {}

    private static Path part(Path stage, JournalTasks.Task task) {
        return stage.resolve(task.ordinal() + ".part");
    }

    private static void removePart(Path part) throws IOException {
        VerifiedCopy.requireDirectory(part.getParent());
        Files.deleteIfExists(part);
    }

    private static String errorCode(IOException error) {
        return error instanceof VerifiedCopy.CopyFailure copy ? copy.code
                : TransientIoRetry.isTransient(error) ? TransientIoRetry.errorCode(error) : "io_error";
    }
}
