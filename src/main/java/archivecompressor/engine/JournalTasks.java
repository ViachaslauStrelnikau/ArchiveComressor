package archivecompressor.engine;

import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

final class JournalTasks {
    private final Connection connection;

    record Task(long ordinal, ArchivePlan.FileTask file, String state, String outputHash) {}

    JournalTasks(Connection connection) {
        this.connection = connection;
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
        List<Task> result = new ArrayList<>();
        try (var statement = connection.prepareStatement("""
                SELECT ordinal, input_path, output_path, size, modified, category, state, output_hash
                FROM task WHERE state = ? AND ordinal > ? ORDER BY ordinal LIMIT ?
                """)) {
            statement.setString(1, state);
            statement.setLong(2, after);
            statement.setInt(3, limit);
            try (var rows = statement.executeQuery()) {
                while (rows.next()) {
                    var file = new ArchivePlan.FileTask(Path.of(rows.getString("input_path")), Path.of(rows.getString("output_path")),
                            rows.getLong("size"), FileTime.from(Instant.parse(rows.getString("modified"))),
                            ArchivePlan.Category.valueOf(rows.getString("category")));
                    result.add(new Task(rows.getLong("ordinal"), file, rows.getString("state"), rows.getString("output_hash")));
                }
            }
        }
        return result;
    }

    void update(Task task, String state, String hash, String error) throws SQLException {
        try (var statement = connection.prepareStatement("""
                UPDATE task SET state = ?, output_hash = ?, error_code = ? WHERE ordinal = ? AND state = ?
                """)) {
            statement.setString(1, state);
            statement.setString(2, hash);
            statement.setString(3, error);
            statement.setLong(4, task.ordinal());
            statement.setString(5, task.state());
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

    void issue(Path path, ArchivePlan.Reason reason) throws SQLException {
        try (var statement = connection.prepareStatement("INSERT INTO issue (path, reason) VALUES (?, ?) ON CONFLICT(path) DO NOTHING")) {
            statement.setString(1, path.toString());
            statement.setString(2, reason.name());
            statement.executeUpdate();
        }
    }
}
