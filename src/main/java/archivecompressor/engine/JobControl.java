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

    public record Saved(JobJournal.Snapshot snapshot, boolean writerActive) {}

    public static Optional<Saved> find(Path output) throws IOException, SQLException {
        var workspace = JobWorkspace.forDestination(output);
        if (!Files.exists(workspace.journal(), NOFOLLOW_LINKS)) {
            return Optional.empty();
        }
        return Optional.of(new Saved(JobJournal.read(workspace), workspace.writerActive()));
    }

    public static JobJournal.Snapshot pause(Path output) throws IOException, SQLException, InterruptedException {
        JobWorkspace workspace = JobWorkspace.forDestination(output);
        var observed = JobJournal.read(workspace);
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
            var current = JobJournal.read(workspace);
            if (!Objects.equals(token, current.runToken())
                    || !isRunning(current.state()) && !current.state().equals("paused")) {
                return current;
            }
            if (!workspace.writerActive()) {
                return JobJournal.read(workspace);
            }
            Thread.sleep(100);
        }
    }

    private static boolean isRunning(String state) {
        return state.equals("running") || state.equals("pausing");
    }
}
