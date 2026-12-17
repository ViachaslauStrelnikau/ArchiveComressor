package archivecompressor.engine;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorCompletionService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

final class ZipPass {
    private final ZipJournal journal;
    private final JournalTasks tasks;
    private final ArchivePaths roots;
    private final Path stage;
    private final Consumer<JobEvent> events;
    private final String jobId;
    private final boolean overwrite;
    private final java.util.Map<Long, Integer> sourceRetries = new java.util.HashMap<>();

    ZipPass(ZipJournal journal, JournalTasks tasks, ArchivePaths roots, Path stage, Consumer<JobEvent> events, String jobId,
            boolean overwrite) {
        this.journal = journal;
        this.tasks = tasks;
        this.roots = roots;
        this.stage = stage;
        this.events = events;
        this.jobId = jobId;
        this.overwrite = overwrite;
    }

    String run(String pinnedVersion, Parallelism jobs, CopyJob.Cancellation cancellation) throws IOException, SQLException {
        recover("archived");
        recover("publishing");
        recover("staging");
        var pending = journal.first("queued", 0);
        if (pending.isEmpty()) {
            return null;
        }
        Path directory = NativeTools.configuredDirectory();
        boolean available = pinnedVersion != null && !pinnedVersion.equals(NativeTools.UNAVAILABLE)
                && pinnedVersion.equals(NativeTools.probe(directory, NativeTools.Tool.SEVEN_ZIP));
        Path sevenZip = directory.resolve(NativeTools.Tool.SEVEN_ZIP.executable);
        int limit = jobs.workers(32L * 1024 * 1024);
        try (var pool = Executors.newFixedThreadPool(limit)) {
            var results = new ExecutorCompletionService<Staged>(pool);
            int active = 0;
            long reserved = 0;
            boolean pausing = false;
            try {
                while (!cancellation.stopped()) {
                    if (!pausing && tasks.pauseRequested()) {
                        pausing = true;
                        tasks.state("pausing");
                        events.accept(new JobEvent.Pausing(jobId));
                    }
                    while (!pausing && pending.isPresent() && active < limit
                            && !cancellation.stopped() && !tasks.pauseRequested()) {
                        var group = pending.orElseThrow();
                        try {
                            group = journal.refresh(group, tasks, roots.input());
                        } catch (IOException ex) {
                            fallback(group, reason(ex));
                            pending = journal.first("queued", 0);
                            continue;
                        }
                        long free = Files.getFileStore(stage).getUsableSpace();
                        if (!available) {
                            fallback(group, "zip_tool_unavailable");
                        } else if (group.bytes() > Math.max(0, free - reserved) / 2) {
                            if (active > 0) {
                                break;
                            }
                            fallback(group, "zip_insufficient_temporary_space");
                        } else {
                            journal.state(group, "staging");
                            var members = journal.members(group);
                            Files.deleteIfExists(partial(group));
                            progress(group, "checking_zip_sources");
                            var currentGroup = group;
                            results.submit(() -> prepare(sevenZip, currentGroup, members));
                            active++;
                            reserved += 2 * group.bytes();
                        }
                        pending = journal.first("queued", 0);
                    }
                    if (active == 0) {
                        if (pausing || pending.isEmpty()) {
                            return pausing ? "paused" : null;
                        }
                        continue;
                    }
                    var completed = results.poll(100, TimeUnit.MILLISECONDS);
                    if (completed != null && !cancellation.stopped()) {
                        var result = completed.get();
                        active--;
                        reserved -= 2 * result.group().bytes();
                        publish(result);
                        if (pending.isEmpty()) pending = journal.first("queued", 0);
                    }
                }
                return "stopped";
            } catch (InterruptedException ex) {
                cancellation.stop();
                Thread.currentThread().interrupt();
                return "stopped";
            } catch (ExecutionException ex) {
                throw new IOException("Сбой упаковки ZIP.", ex.getCause());
            } finally {
                pool.shutdownNow();
            }
        } finally {
            if (cancellation.stopped()) {
                recover("staging");
            }
        }
    }

    private record Staged(ZipJournal.Group group, ZipArchive.Prepared prepared, IOException error) {}

    private Staged prepare(Path sevenZip, ZipJournal.Group group, java.util.List<ZipJournal.Member> members) {
        try {
            return new Staged(group, ZipArchive.prepare(sevenZip, roots, stage, partial(group), group, members,
                    phase -> progress(group, phase)), null);
        } catch (IOException ex) {
            return new Staged(group, null, ex);
        }
    }

    private void publish(Staged staged) throws SQLException, IOException {
        var group = staged.group();
        Path candidate = partial(group);
        try {
            if (staged.error() != null) {
                throw staged.error();
            }
            Path target = VerifiedCopy.destination(roots.output(), group.output(), false);
            var result = staged.prepared();
            for (var member : journal.members(group)) {
                Path source = VerifiedCopy.destination(roots.input(), member.source().relativePath(), false);
                if (ArchivePlanner.hasAlternateStreams(source))
                    throw new VerifiedCopy.CopyFailure("source_changed", source);
            }
            journal.beforePublication(group, result.candidate(), result.sourceHashes());
            VerifiedCopy.publish(candidate, target, overwrite);
            journal.finish(group, "archived", "archived", null);
            events.accept(new JobEvent.Finished(jobId, -group.id(), group.output(), "archived", null));
        } catch (IOException ex) {
            if (ex instanceof VerifiedCopy.CopyFailure failure && failure.code.equals("source_changed")
                    && sourceRetries.merge(group.id(), 1, Integer::sum) <= 2) {
                journal.state(group, "queued");
            } else {
                fallbackActive(group, reason(ex));
            }
        } finally {
            Files.deleteIfExists(candidate);
        }
    }

    private void progress(ZipJournal.Group group, String phase) {
        events.accept(new JobEvent.Progress(jobId, -group.id(), group.output(), phase, 0));
    }

    private void recover(String state) throws IOException, SQLException {
        long after = 0;
        for (var next = journal.first(state, after); next.isPresent(); next = journal.first(state, after)) {
            var group = next.orElseThrow();
            after = group.id();
            if (state.equals("staging")) {
                Files.deleteIfExists(partial(group));
                journal.state(group, "queued");
                continue;
            }
            Path target;
            try {
                target = VerifiedCopy.destination(roots.output(), group.output(), false);
                if (VerifiedCopy.matches(target, group.hash())) {
                    if (state.equals("publishing")) {
                        journal.finish(group, "archived", "archived", null);
                    }
                } else if (state.equals("publishing")
                        && VerifiedCopy.canRetryPublication(target, partial(group), group.hash(), overwrite)) {
                    journal.state(group, "queued");
                } else {
                    journal.finish(group, "failed", "failed", "output_conflict");
                }
            } catch (IOException ex) {
                journal.finish(group, "failed", "failed", reason(ex));
            }
            Files.deleteIfExists(partial(group));
        }
    }

    private Path partial(ZipJournal.Group group) {
        return stage.resolve("zip-" + group.id() + ".part");
    }

    private void fallback(ZipJournal.Group group, String reason) throws SQLException {
        journal.finish(group, "skipped", "queued", reason);
    }

    private void fallbackActive(ZipJournal.Group group, String reason) throws SQLException {
        fallback(group, reason);
        events.accept(new JobEvent.Finished(jobId, -group.id(), group.output(), "fallback", reason));
    }

    private static String reason(IOException ex) {
        return ex instanceof VerifiedCopy.CopyFailure failure ? failure.code : "zip_io_error";
    }
}
