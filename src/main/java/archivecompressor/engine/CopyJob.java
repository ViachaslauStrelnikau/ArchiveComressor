package archivecompressor.engine;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;

import static java.nio.file.LinkOption.NOFOLLOW_LINKS;

public final class CopyJob {
    private static final int PAGE_SIZE = 64;

    public JobJournal.Snapshot start(Path input, Path output, CompressionSettings compression, Parallelism jobs, String version)
            throws IOException, SQLException {
        ArchivePlan plan = new ArchivePlanner().analyze(input, output, jobs);
        JobWorkspace workspace = JobWorkspace.forDestination(plan.paths().output());
        if (!workspace.destination().equals(plan.paths().output())) {
            throw new IOException("Путь назначения изменился после анализа.");
        }
        try (var ignored = workspace.lock()) {
            JobJournal.initialize(workspace, plan, compression, jobs, version);
            return execute(workspace);
        }
    }

    public JobJournal.Snapshot resume(Path output) throws IOException, SQLException {
        JobWorkspace workspace = JobWorkspace.forDestination(output);
        JobJournal.status(output);
        try (var ignored = workspace.lock()) {
            var stored = JobJournal.read(workspace);
            if (stored.state().startsWith("completed")) {
                throw new IOException("Задание уже завершено.");
            }
            return execute(workspace);
        }
    }

    private JobJournal.Snapshot execute(JobWorkspace workspace) throws IOException, SQLException {
        var stored = JobJournal.read(workspace);
        var roots = ArchivePaths.resolve(stored.input(), stored.output());
        if (!roots.input().equals(stored.input()) || !roots.output().equals(workspace.destination())) {
            throw new IOException("Исходный путь или назначение изменились после планирования.");
        }
        try (var connection = JobJournal.openForExecution(workspace)) {
            var journal = new JournalTasks(connection);
            journal.state("running");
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
            for (var batch = journal.page("queued", 0, PAGE_SIZE); !batch.isEmpty(); batch = journal.page("queued", 0, PAGE_SIZE)) {
                for (var task : batch) {
                    copy(journal, roots, stage, task);
                }
            }
            var latest = JobJournal.read(workspace);
            journal.state(latest.errors() > 0 || latest.issues() > 0 ? "completed_with_exceptions" : "completed");
        }
        return JobJournal.read(workspace);
    }

    private static void reconcile(JournalTasks journal, Path output, Path stage, String state) throws SQLException {
        long after = 0;
        for (var batch = journal.page(state, after, PAGE_SIZE); !batch.isEmpty(); batch = journal.page(state, after, PAGE_SIZE)) {
            for (var task : batch) {
                after = task.ordinal();
                try {
                    Path target = VerifiedCopy.destination(output, task.file().outputPath(), false);
                    if (VerifiedCopy.matches(target, task.outputHash())) {
                        if (!state.equals("copied")) {
                            journal.update(task, "copied", task.outputHash(), null);
                        }
                    } else if (state.equals("publishing") && !Files.exists(target, NOFOLLOW_LINKS)) {
                        journal.update(task, "queued", null, null);
                    } else {
                        journal.update(task, "failed", task.outputHash(), "output_conflict");
                    }
                } catch (IOException ex) {
                    journal.update(task, "failed", task.outputHash(), errorCode(ex));
                }
                if (!state.equals("copied")) {
                    try {
                        removePart(part(stage, task));
                    } catch (IOException ignored) {
                        // Keep the protected workspace intact if cleanup fails.
                    }
                }
            }
        }
    }

    private static void copy(JournalTasks journal, ArchivePaths roots, Path stage, JournalTasks.Task queued) throws SQLException {
        Path temporary = part(stage, queued);
        var current = queued;
        try {
            VerifiedCopy.requireDirectory(stage);
            removePart(temporary);
            Path target = VerifiedCopy.destination(roots.output(), queued.file().outputPath(), false);
            if (Files.exists(target, NOFOLLOW_LINKS)) {
                throw new VerifiedCopy.CopyFailure("output_conflict", target);
            }
            String hash = VerifiedCopy.stage(roots.input(), queued.file(), temporary);
            journal.update(current, "publishing", hash, null);
            current = new JournalTasks.Task(queued.ordinal(), queued.file(), "publishing", hash);
            VerifiedCopy.publish(temporary, target);
            journal.update(current, "copied", hash, null);
        } catch (IOException ex) {
            journal.update(current, "failed", current.outputHash(), errorCode(ex));
            try {
                removePart(temporary);
            } catch (IOException ignored) {
                // A failed cleanup can be retried from the workspace.
            }
        }
    }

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
