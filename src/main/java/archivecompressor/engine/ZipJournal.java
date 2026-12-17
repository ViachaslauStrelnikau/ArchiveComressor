package archivecompressor.engine;

import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeSet;

final class ZipJournal {
    private final Connection connection;

    record Group(long id, Path output, long bytes, String state, String hash) {}
    record Member(long ordinal, ArchivePlan.FileTask source) {}

    ZipJournal(Connection connection) {
        this.connection = connection;
    }

    static void createSchema(Statement statement) throws SQLException {
        statement.execute("""
                CREATE TABLE zip_group (
                    id INTEGER PRIMARY KEY,
                    output_path TEXT NOT NULL UNIQUE,
                    source_bytes INTEGER NOT NULL,
                    state TEXT NOT NULL DEFAULT 'queued',
                    output_hash TEXT,
                    result_bytes INTEGER
                )
                """);
        statement.execute("ALTER TABLE task ADD COLUMN archive_ref INTEGER");
        statement.execute("CREATE INDEX zip_member ON task (archive_ref, ordinal)");
    }

    void plan(ArchivePlan plan) throws SQLException {
        var reserved = new TreeSet<>(String.CASE_INSENSITIVE_ORDER);
        plan.directories().forEach(path -> reserved.add(path.toString()));
        plan.files().forEach(file -> reserved.add(file.outputPath().toString()));
        plan.issues().forEach(issue -> reserved.add(issue.relativePath().toString()));
        try (var group = connection.prepareStatement("""
                     INSERT INTO zip_group (id, output_path, source_bytes) VALUES (?, ?, ?)
                     """);
             var member = connection.prepareStatement("""
                     UPDATE task SET archive_ref = ?, state = 'zip_pending' WHERE input_path = ?
                     """)) {
            long id = 0;
            for (var file : plan.files()) {
                if (!file.usesZip()) {
                    continue;
                }
                group.setLong(1, ++id);
                group.setString(2, reserve(file.outputPath(), reserved).toString());
                group.setLong(3, file.size());
                group.executeUpdate();
                member.setLong(1, id);
                member.setString(2, file.relativePath().toString());
                member.executeUpdate();
            }
        }
    }

    private static Path reserve(Path document, TreeSet<String> reserved) {
        String original = document.getFileName().toString();
        int extension = original.lastIndexOf('.');
        String stem = extension > 0 ? original.substring(0, extension) : original;
        Path name = document.resolveSibling(stem + ".zip");
        for (int suffix = 2; !reserved.add(name.toString()); suffix++) {
            name = document.resolveSibling(stem + "-" + suffix + ".zip");
        }
        return name;
    }

    Optional<Group> first(String state, long after) throws SQLException {
        try (var query = connection.prepareStatement("""
                SELECT id, output_path, source_bytes, state, output_hash FROM zip_group
                WHERE state = ? AND id > ? ORDER BY id LIMIT 1
                """)) {
            query.setString(1, state);
            query.setLong(2, after);
            try (ResultSet row = query.executeQuery()) {
                return row.next() ? Optional.of(new Group(row.getLong(1), Path.of(row.getString(2)),
                        row.getLong(3), row.getString(4), row.getString(5))) : Optional.empty();
            }
        }
    }

    List<Member> members(Group group) throws SQLException {
        var result = new ArrayList<Member>();
        try (var query = connection.prepareStatement("""
                SELECT ordinal, input_path, output_path, size, modified, category FROM task
                WHERE archive_ref = ? ORDER BY ordinal
                """)) {
            query.setLong(1, group.id());
            try (var rows = query.executeQuery()) {
                while (rows.next()) {
                    var source = new ArchivePlan.FileTask(Path.of(rows.getString(2)), Path.of(rows.getString(3)),
                            rows.getLong(4), FileTime.from(Instant.parse(rows.getString(5))),
                            ArchivePlan.Category.valueOf(rows.getString(6)));
                    result.add(new Member(rows.getLong(1), source));
                }
            }
        }
        return result;
    }

    Group refresh(Group group, JournalTasks tasks, Path input) throws SQLException, java.io.IOException {
        long bytes = 0;
        for (var member : members(group)) {
            var task = new JournalTasks.Task(member.ordinal(), member.source(), "zip_pending", null, null);
            bytes = Math.addExact(bytes, tasks.refresh(input, task).file().size());
        }
        try (var update = connection.prepareStatement("UPDATE zip_group SET source_bytes = ? WHERE id = ? AND state = 'queued'")) {
            update.setLong(1, bytes);
            update.setLong(2, group.id());
            if (update.executeUpdate() != 1) throw new SQLException("Unexpected ZIP state: " + group.id());
        }
        return new Group(group.id(), group.output(), bytes, group.state(), group.hash());
    }

    void beforePublication(Group group, CandidateFile candidate, Map<Long, String> sourceHashes) throws SQLException {
        transaction(() -> {
            try (var change = connection.prepareStatement("""
                    UPDATE zip_group SET state = 'publishing', output_hash = ?, result_bytes = ? WHERE id = ?
                    """);
                 var hashes = connection.prepareStatement("UPDATE task SET output_hash = ? WHERE ordinal = ? AND archive_ref = ?")) {
                change.setString(1, candidate.sha256());
                change.setLong(2, candidate.bytes());
                change.setLong(3, group.id());
                change.executeUpdate();
                for (var source : sourceHashes.entrySet()) {
                    hashes.setString(1, source.getValue());
                    hashes.setLong(2, source.getKey());
                    hashes.setLong(3, group.id());
                    hashes.addBatch();
                }
                hashes.executeBatch();
            }
        });
    }

    void state(Group group, String state) throws SQLException {
        try (var change = connection.prepareStatement("UPDATE zip_group SET state = ? WHERE id = ?")) {
            change.setString(1, state);
            change.setLong(2, group.id());
            change.executeUpdate();
        }
    }

    void finish(Group group, String groupState, String memberState, String reason) throws SQLException {
        transaction(() -> {
            state(group, groupState);
            try (var change = connection.prepareStatement("""
                    UPDATE task SET state = ?, error_code = ?,
                                    output_hash = CASE WHEN ? = 'archived' THEN output_hash ELSE NULL END
                    WHERE archive_ref = ?
                    """)) {
                change.setString(1, memberState);
                change.setString(2, reason);
                change.setString(3, memberState);
                change.setLong(4, group.id());
                change.executeUpdate();
            }
        });
    }

    private void transaction(SqlWork work) throws SQLException {
        connection.setAutoCommit(false);
        try {
            work.perform();
            connection.commit();
        } catch (SQLException | RuntimeException ex) {
            try {
                connection.rollback();
            } catch (SQLException rollback) {
                ex.addSuppressed(rollback);
            }
            throw ex;
        } finally {
            connection.setAutoCommit(true);
        }
    }

    @FunctionalInterface
    private interface SqlWork {
        void perform() throws SQLException;
    }
}
