package archivecompressor.engine;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.util.Objects;
import java.util.Optional;

import static java.nio.file.LinkOption.NOFOLLOW_LINKS;

public final class JobControl {
    private JobControl() {}

    public record Saved(JobJournal.Snapshot snapshot, boolean writerActive) {
        public boolean completed() {
            return JobJournal.completed(snapshot);
        }
    }

    public static void checkNewDestination(Path output) throws IOException, SQLException {
        Path target = ArchivePaths.resolveDestination(output);
        var existing = find(target);
        if (existing.isPresent()) {
            var job = existing.get();
            if (job.completed()) {
                throw new IOException("В этой папке уже есть результат. Нажмите «Новое задание» и выберите пустую выходную папку.");
            }
            if (job.writerActive()) {
                throw new IOException("В этой папке выполняется задание. Для нового задания выберите другую папку.");
            }
            throw new IOException("Для этой папки сохранено незавершённое задание. Нажмите «Продолжить» или выберите другую папку.");
        }
        JobJournal.checkEmptyDestination(target);
    }

    public static Optional<Saved> find(Path output) throws IOException, SQLException {
        var workspace = JobWorkspace.forDestination(output);
        try {
            if (Files.exists(workspace.journal(), NOFOLLOW_LINKS)) {
                var snapshot = JobJournal.current(workspace);
                return Optional.of(new Saved(snapshot, !JobJournal.completed(snapshot) && workspace.writerActive()));
            }
        } catch (IOException | SQLException failure) {
            var completed = JobHistory.find(workspace);
            if (completed.isPresent()) {
                return completed.map(snapshot -> new Saved(snapshot, false));
            }
            throw failure;
        }
        return JobHistory.find(workspace).map(snapshot -> new Saved(snapshot, false));
    }

    public static JobJournal.Snapshot pause(Path output) throws IOException, SQLException, InterruptedException {
        JobWorkspace workspace = JobWorkspace.forDestination(output);
        try {
            return pause(workspace);
        } catch (IOException | SQLException failure) {
            var completed = JobHistory.find(workspace);
            if (completed.isPresent()) {
                return completed.get();
            }
            throw failure;
        }
    }

    private static JobJournal.Snapshot pause(JobWorkspace workspace) throws IOException, SQLException, InterruptedException {
        var observed = JobJournal.current(workspace);
        String token = observed.runToken();
        if (isRunning(observed.state()) && token != null && workspace.writerActive()) {
            try (var connection = JobJournal.connect(workspace.journal(), false);
                 var request = connection.prepareStatement("""
                         UPDATE job SET pause_token = ? WHERE singleton = 1 AND run_token = ?
                             AND state IN ('running', 'pausing')
                         """)) {
                request.setString(1, token);
                request.setString(2, token);
                request.executeUpdate();
            }
        } else if (!observed.state().equals("paused")) {
            return observed;
        }

        while (true) {
            var current = JobJournal.current(workspace);
            if (!Objects.equals(token, current.runToken())
                    || !isRunning(current.state()) && !current.state().equals("paused")) {
                return current;
            }
            if (!workspace.writerActive()) {
                return JobJournal.current(workspace);
            }
            Thread.sleep(100);
        }
    }

    private static boolean isRunning(String state) {
        return state.equals("running") || state.equals("pausing");
    }
}
