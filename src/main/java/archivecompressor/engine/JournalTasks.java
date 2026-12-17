package archivecompressor.engine;

import java.nio.file.Path;
import java.nio.file.Files;
import java.io.IOException;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

final class JournalTasks {
    private final Connection connection;

    record Task(long ordinal, ArchivePlan.FileTask file, String state, String outputHash, Path movOutput) {
        Path publicationPath(boolean optimized) {
            return optimized && movOutput != null ? movOutput : file.outputPath();
        }

        Task withState(String nextState, String hash) {
            return new Task(ordinal, file, nextState, hash, movOutput);
        }
    }

    JournalTasks(Connection connection) {
        this.connection = connection;
    }

    Task refresh(Path input, Task task) throws IOException, SQLException {
        Path source = VerifiedCopy.destination(input, task.file().relativePath(), false);
        var attributes = Files.readAttributes(source, BasicFileAttributes.class, java.nio.file.LinkOption.NOFOLLOW_LINKS);
        if (!attributes.isRegularFile() || attributes.isOther() || attributes.isSymbolicLink()) {
            throw new VerifiedCopy.CopyFailure("source_changed", source);
        }
        var previous = task.file();
        if (previous.size() == attributes.size() && previous.modified().equals(attributes.lastModifiedTime())) {
            return task;
        }
        try (var update = connection.prepareStatement("UPDATE task SET size = ?, modified = ? WHERE ordinal = ? AND state = ?")) {
            update.setLong(1, attributes.size());
            update.setString(2, attributes.lastModifiedTime().toInstant().toString());
            update.setLong(3, task.ordinal());
            update.setString(4, task.state());
            if (update.executeUpdate() != 1) throw new SQLException("Unexpected task state: " + task.ordinal());
        }
        var file = new ArchivePlan.FileTask(previous.relativePath(), previous.outputPath(), attributes.size(),
                attributes.lastModifiedTime(), previous.category());
        return new Task(task.ordinal(), file, task.state(), task.outputHash(), task.movOutput());
    }

    void setStreamHash(long ordinal, String hash) throws SQLException {
        try (var statement = connection.prepareStatement("INSERT INTO stream_hash VALUES (?, ?) ON CONFLICT(ordinal) DO UPDATE SET hash = excluded.hash")) {
            statement.setLong(1, ordinal);
            statement.setString(2, hash);
            statement.executeUpdate();
        }
    }

    String streamHash(long ordinal) throws SQLException {
        try (var statement = connection.prepareStatement("SELECT hash FROM stream_hash WHERE ordinal = ?")) {
            statement.setLong(1, ordinal);
            try (var row = statement.executeQuery()) { return row.next() ? row.getString(1) : null; }
        }
    }

    List<Path> directories() throws SQLException {
        List<Path> result = new ArrayList<>();
        try (var statement = connection.createStatement();
             var rows = statement.executeQuery("SELECT path FROM directory ORDER BY ordinal")) {
            while (rows.next()) {
                result.add(Path.of(rows.getString(1)));
            }
        }
        return result;
    }

    List<Task> page(String state, long after, int limit) throws SQLException {
        return page(state, after, limit, Long.MAX_VALUE);
    }

    List<Task> page(String state, long after, int limit, long maximumSize) throws SQLException {
        List<Task> result = new ArrayList<>();
        try (var statement = connection.prepareStatement("""
                SELECT ordinal, input_path, output_path, size, modified, category, state, output_hash, mov_output_path
                FROM task WHERE state = ? AND ordinal > ? AND size <= ? ORDER BY ordinal LIMIT ?
                """)) {
            statement.setString(1, state);
            statement.setLong(2, after);
            statement.setLong(3, maximumSize);
            statement.setInt(4, limit);
            try (var rows = statement.executeQuery()) {
                while (rows.next()) {
                    var file = new ArchivePlan.FileTask(Path.of(rows.getString("input_path")), Path.of(rows.getString("output_path")),
                            rows.getLong("size"), FileTime.from(Instant.parse(rows.getString("modified"))),
                            ArchivePlan.Category.valueOf(rows.getString("category")));
                    String movOutput = rows.getString("mov_output_path");
                    result.add(new Task(rows.getLong("ordinal"), file, rows.getString("state"), rows.getString("output_hash"),
                            movOutput == null ? null : Path.of(movOutput)));
                }
            }
        }
        return result;
    }

    void update(Task task, String state, String hash, String error) throws SQLException {
        update(task, state, hash, error, null);
    }

    void update(Task task, String state, String hash, String error, Long resultBytes) throws SQLException {
        try (var statement = connection.prepareStatement("""
                UPDATE task SET state = ?, output_hash = ?,
                                error_code = CASE WHEN ? = 'staging' AND archive_ref IS NULL THEN NULL
                                                  ELSE COALESCE(?, error_code) END,
                                result_bytes = CASE WHEN ? = 'queued' THEN NULL ELSE COALESCE(?, result_bytes) END
                WHERE ordinal = ? AND state = ?
                """)) {
            statement.setString(1, state);
            statement.setString(2, hash);
            statement.setString(3, state);
            statement.setString(4, error);
            statement.setString(5, state);
            statement.setObject(6, resultBytes);
            statement.setLong(7, task.ordinal());
            statement.setString(8, task.state());
            if (statement.executeUpdate() != 1) {
                throw new SQLException("Unexpected task state: " + task.ordinal());
            }
        }
    }

    void state(String state) throws SQLException {
        try (var statement = connection.prepareStatement("UPDATE job SET state = ? WHERE singleton = 1")) {
            statement.setString(1, state);
            if (statement.executeUpdate() != 1) {
                throw new SQLException("Job row is unavailable");
            }
        }
    }

    void startRun(Parallelism jobs) throws SQLException {
        try (var statement = connection.prepareStatement("""
                UPDATE job SET state = 'running', run_token = ?, pause_token = NULL, job_limit = ? WHERE singleton = 1
                """)) {
            statement.setString(1, java.util.UUID.randomUUID().toString());
            statement.setObject(2, jobs.limit().isPresent() ? jobs.limit().getAsInt() : null);
            if (statement.executeUpdate() != 1) {
                throw new SQLException("Job row is unavailable");
            }
        }
    }

    boolean pauseRequested() throws SQLException {
        try (var statement = connection.createStatement();
             var row = statement.executeQuery("SELECT run_token = pause_token FROM job WHERE singleton = 1")) {
            return row.next() && row.getBoolean(1);
        }
    }

    void issue(Path path, ArchivePlan.Reason reason) throws SQLException {
        try (var statement = connection.prepareStatement("INSERT INTO issue (path, reason) VALUES (?, ?) ON CONFLICT(path) DO NOTHING")) {
            statement.setString(1, path.toString());
            statement.setString(2, reason.name());
            statement.executeUpdate();
        }
    }
}
