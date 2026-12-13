package archivecompressor.engine;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Consumer;

import static java.nio.file.LinkOption.NOFOLLOW_LINKS;

final class ZipPass {
    private final ZipJournal journal;
    private final JournalTasks tasks;
    private final ArchivePaths roots;
    private final Path stage;
    private final Consumer<JobEvent> events;
    private final String jobId;

    ZipPass(ZipJournal journal, JournalTasks tasks, ArchivePaths roots, Path stage, Consumer<JobEvent> events, String jobId) {
        this.journal = journal;
        this.tasks = tasks;
        this.roots = roots;
        this.stage = stage;
        this.events = events;
        this.jobId = jobId;
    }

    String run(String pinnedVersion, CopyJob.Cancellation cancellation) throws IOException, SQLException {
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
        try (var worker = Executors.newSingleThreadExecutor()) {
            while (pending.isPresent()) {
                if (cancellation.stopped()) {
                    return "stopped";
                }
                if (tasks.pauseRequested()) {
                    tasks.state("pausing");
                    events.accept(new JobEvent.Pausing(jobId));
                    return "paused";
                }
                ZipJournal.Group group = pending.orElseThrow();
                if (!available) {
                    fallback(group, "zip_tool_unavailable");
                } else if (group.bytes() > Files.getFileStore(stage).getUsableSpace() / 2) {
                    fallback(group, "zip_insufficient_temporary_space");
                } else {
                    journal.state(group, "staging");
                    var members = journal.members(group);
                    Path candidate = partial(group);
                    Files.deleteIfExists(candidate);
                    events.accept(new JobEvent.Progress(jobId, -group.id(), group.output(), "checking_zip_sources", 0));
                    var future = worker.submit(() -> ZipArchive.prepare(sevenZip, roots, stage, candidate, group, members,
                            phase -> events.accept(new JobEvent.Progress(jobId, -group.id(), group.output(), phase, 0))));
                    try {
                        ZipArchive.Prepared result;
                        while (true) {
                            if (cancellation.stopped()) {
                                future.cancel(true);
                                return "stopped";
                            }
                            try {
                                result = future.get(100, TimeUnit.MILLISECONDS);
                                break;
                            } catch (TimeoutException ignored) {
                                // Keep waiting while an active archive drains.
                            }
                        }
                        Path target = VerifiedCopy.destination(roots.output(), group.output(), false);
                        if (!cancellation.stopped()) {
                            journal.beforePublication(group, result.candidate(), result.sourceHashes());
                            VerifiedCopy.publish(candidate, target);
                            journal.finish(group, "archived", "archived", null);
                            events.accept(new JobEvent.Finished(jobId, -group.id(), group.output(), "archived", null));
                        } else {
                            return "stopped";
                        }
                    } catch (InterruptedException ex) {
                        future.cancel(true);
                        cancellation.stop();
                        Thread.currentThread().interrupt();
                        return "stopped";
                    } catch (ExecutionException ex) {
                        if (!(ex.getCause() instanceof IOException)) {
                            throw new IOException("Сбой упаковки ZIP.", ex.getCause());
                        }
                        fallbackActive(group, reason((IOException) ex.getCause()));
                    } catch (IOException ex) {
                        fallbackActive(group, reason(ex));
                    } finally {
                        if (!cancellation.stopped()) {
                            Files.deleteIfExists(candidate);
                        }
                    }
                }
                pending = journal.first("queued", 0);
            }
        } finally {
            if (cancellation.stopped()) {
                recover("staging");
            }
        }
        return null;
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
                } else if (state.equals("publishing") && !Files.exists(target, NOFOLLOW_LINKS)) {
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
