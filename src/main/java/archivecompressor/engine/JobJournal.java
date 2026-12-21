package archivecompressor.engine;

import org.sqlite.SQLiteConfig;
import org.sqlite.SQLiteOpenMode;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.UUID;

import static java.nio.file.LinkOption.NOFOLLOW_LINKS;

public final class JobJournal {
    private static final int SCHEMA_VERSION = 11;
    private static final int BUSY_TIMEOUT_MS = 5000;

    private JobJournal() {}

    public record Snapshot(String jobId, Path input, Path output, CompressionSettings compression, Parallelism jobs,
                           String state, long sourceBytes, int files, int issues, int copied, int errors,
                           long processedBytes, String engineVersion, Instant createdAt, String runToken,
                           int queued, int active, Optional<Path> report, Map<String, String> tools, int archived,
                           int optimized, long resultBytes, boolean pauseRequested, int profileVersion) {}

    public static Snapshot status(Path output) throws IOException, SQLException {
        return current(JobWorkspace.forDestination(output));
    }

    static Snapshot current(JobWorkspace workspace) throws IOException, SQLException {
        try {
            if (Files.exists(workspace.journal(), NOFOLLOW_LINKS)) {
                return read(workspace);
            }
        } catch (IOException | SQLException failure) {
            var completed = JobHistory.find(workspace);
            if (completed.isPresent()) {
                return completed.get();
            }
            throw failure;
        }
        var completed = JobHistory.find(workspace);
        return completed.isPresent() ? completed.get() : read(workspace);
    }

    static boolean completed(Snapshot snapshot) {
        return snapshot.state().equals("completed") || snapshot.state().equals("completed_with_exceptions");
    }

    static void initialize(JobWorkspace workspace, ArchivePlan plan, CompressionSettings compression, Parallelism jobs,
                           String version) throws IOException, SQLException {
        initialize(workspace, plan, compression, jobs, version, Map.of());
    }

    static void initialize(JobWorkspace workspace, ArchivePlan plan, CompressionSettings compression, Parallelism jobs,
                           String version, Map<String, String> tools) throws IOException, SQLException {
        initialize(workspace, plan, compression, jobs, version, tools, DestinationMode.EMPTY);
    }

    static void initialize(JobWorkspace workspace, ArchivePlan plan, CompressionSettings compression, Parallelism jobs,
                           String version, Map<String, String> tools, DestinationMode destinationMode)
            throws IOException, SQLException {
        if (Files.exists(workspace.journal(), NOFOLLOW_LINKS)) {
            throw new IOException("В назначении уже есть задание. Используйте status или resume.");
        }
        Path pending = Files.createTempFile(workspace.serviceDirectory(), "initialize-", ".sqlite");
        try {
            try (var connection = connect(pending, false)) {
                connection.setAutoCommit(false);
                createSchema(connection);
                insertJob(connection, plan, compression, jobs, version, destinationMode == DestinationMode.REPLACE_FILES);
                insertPlan(connection, plan);
                if (compression.videoQuality() != CompressionSettings.VideoQuality.ORIGINAL) {
                    MovOutputs.reserve(connection, plan, destinationMode == DestinationMode.REPLACE_FILES);
                }
                if (compression.compressImages() && compression.jpegQuality().isPresent()) {
                    Jpeg2000Outputs.reserve(connection, plan, destinationMode == DestinationMode.REPLACE_FILES);
                }
                insertTools(connection, tools);
                if (compression.compressDocuments() && !tools.isEmpty()) {
                    new ZipJournal(connection).plan(plan);
                }
                connection.commit();
            }
            if (!ArchivePaths.resolve(plan.paths().input(), workspace.destination()).equals(plan.paths())) {
                throw new IOException("Исходный путь или назначение изменились после анализа.");
            }
            destinationMode.prepare(workspace.destination());
            Files.move(pending, workspace.journal());
        } finally {
            Files.deleteIfExists(pending);
        }
        try (var connection = connect(workspace.journal(), false); var statement = connection.createStatement();
             var mode = statement.executeQuery("PRAGMA journal_mode = WAL")) {
            if (!mode.next() || !"wal".equalsIgnoreCase(mode.getString(1))) {
                throw new SQLException("Не удалось включить WAL для журнала задания.");
            }
        }
    }

    static void checkEmptyDestination(Path output) throws IOException {
        if (Files.exists(output, NOFOLLOW_LINKS)) {
            try (var entries = Files.newDirectoryStream(output)) {
                if (entries.iterator().hasNext()) {
                    throw new IOException("В выходной папке уже есть файлы. Для нового задания выберите пустую папку: " + output);
                }
            }
        }
    }

    static Connection connect(Path path, boolean readOnly) throws SQLException {
        var settings = new SQLiteConfig();
        settings.setReadOnly(readOnly);
        settings.setBusyTimeout(BUSY_TIMEOUT_MS);
        Path absolute = path.toAbsolutePath().normalize();
        String uri = absolute.toUri().toASCIIString();
        if (System.getProperty("os.name").startsWith("Windows") && uri.startsWith("file:///")
                && absolute.toString().length() >= 240) {
            // SQLite also opens auxiliary files. Encode the extended Windows path as a file URI.
            settings.setOpenMode(SQLiteOpenMode.OPEN_URI);
            String drivePath = uri.substring("file:///".length()).replace("/", "%5C");
            return DriverManager.getConnection("jdbc:sqlite:file:%5C%5C%3F%5C" + drivePath, settings.toProperties());
        }
        return DriverManager.getConnection("jdbc:sqlite:" + absolute, settings.toProperties());
    }

    static Connection openForExecution(JobWorkspace workspace) throws IOException, SQLException {
        requireJournal(workspace);
        Connection connection = connect(workspace.journal(), false);
        try {
            int schema = schemaVersion(connection);
            if (schema >= 1 && schema < SCHEMA_VERSION) {
                connection.setAutoCommit(false);
                try (var statement = connection.createStatement()) {
                    if (schema == 1) {
                        statement.execute("ALTER TABLE task ADD COLUMN output_hash TEXT");
                        statement.execute("ALTER TABLE task ADD COLUMN error_code TEXT");
                    }
                    if (schema <= 2) {
                        statement.execute("ALTER TABLE job ADD COLUMN run_token TEXT");
                        statement.execute("ALTER TABLE job ADD COLUMN pause_token TEXT");
                    }
                    if (schema <= 3) {
                        statement.execute("CREATE TABLE tool (name TEXT PRIMARY KEY, version TEXT NOT NULL)");
                    }
                    if (schema <= 4) {
                        ZipJournal.createSchema(statement);
                    }
                    if (schema <= 5) {
                        statement.execute("ALTER TABLE task ADD COLUMN result_bytes INTEGER");
                    }
                    if (schema <= 6) {
                        statement.execute("ALTER TABLE job ADD COLUMN overwrite_existing INTEGER NOT NULL DEFAULT 0");
                    }
                    if (schema <= 7) {
                        statement.execute("ALTER TABLE job ADD COLUMN jpeg_progressive INTEGER NOT NULL DEFAULT 1");
                    }
                    if (schema <= 8) {
                        statement.execute("ALTER TABLE job ADD COLUMN compress_images INTEGER NOT NULL DEFAULT 1");
                        statement.execute("ALTER TABLE job ADD COLUMN compress_documents INTEGER NOT NULL DEFAULT 1");
                    }
                    if (schema <= 9) {
                        OutputVerification.createSchema(statement);
                    }
                    statement.execute("ALTER TABLE task ADD COLUMN mov_output_path TEXT");
                    statement.execute("PRAGMA user_version = " + SCHEMA_VERSION);
                    connection.commit();
                    connection.setAutoCommit(true);
                }
            } else if (schema != SCHEMA_VERSION) {
                throw new SQLException("Неподдерживаемая версия журнала: " + schema);
            }
            try (var statement = connection.createStatement()) {
                statement.execute("CREATE TABLE IF NOT EXISTS stream_hash (ordinal INTEGER PRIMARY KEY, hash TEXT NOT NULL)");
            }
            return connection;
        } catch (SQLException | RuntimeException ex) {
            try {
                connection.close();
            } catch (SQLException closeError) {
                ex.addSuppressed(closeError);
            }
            throw ex;
        }
    }

    static boolean overwriteExisting(Connection connection) throws SQLException {
        try (var statement = connection.createStatement();
             var row = statement.executeQuery("SELECT overwrite_existing FROM job WHERE singleton = 1")) {
            return row.next() && row.getBoolean(1);
        }
    }

    private static int schemaVersion(Connection connection) throws SQLException {
        try (var statement = connection.createStatement();
             var row = statement.executeQuery("PRAGMA user_version")) {
            if (!row.next()) {
                throw new SQLException("Не удалось прочитать версию журнала.");
            }
            return row.getInt(1);
        }
    }

    private static void requireJournal(JobWorkspace workspace) throws IOException {
        if (!Files.isRegularFile(workspace.journal(), NOFOLLOW_LINKS)) {
            throw new IOException("Журнал задания отсутствует для назначения: " + workspace.destination());
        }
        workspace.requireServiceDirectory();
    }

    static Snapshot read(JobWorkspace workspace) throws IOException, SQLException {
        requireJournal(workspace);
        try (var connection = connect(workspace.journal(), true)) {
            int schema = schemaVersion(connection);
            Map<String, String> tools = schema >= 4 ? readTools(connection) : Map.of();
            String tokenColumn = schema >= 3 ? "run_token" : "NULL AS run_token";
            String pauseRequested = schema >= 3 ? "COALESCE(pause_token = run_token, 0)" : "0";
            String zipQueued = schema >= 5 ? "(SELECT COUNT(*) FROM zip_group WHERE state = 'queued')" : "0";
            String zipActivity = schema >= 5 ? "(SELECT COUNT(*) FROM zip_group WHERE state IN ('staging', 'publishing'))" : "0";
            String zipBytes = schema >= 5 ? "(SELECT COALESCE(SUM(result_bytes), 0) FROM zip_group WHERE state = 'archived')" : "0";
            String fileBytes = schema >= 6 ? "COALESCE(result_bytes, size)" : "size";
            String progressive = schema >= 8 ? "jpeg_progressive" : "1";
            String images = schema >= 9 ? "compress_images" : "1";
            String documents = schema >= 9 ? "compress_documents" : "1";
            String verificationIssues = schema >= 10 ? """
                    (SELECT COUNT(*) FROM verification_issue v
                     WHERE (v.kind = 'file' AND EXISTS (SELECT 1 FROM task
                                WHERE ordinal = v.ordinal AND state IN ('copied', 'optimized', 'archived')))
                        OR (v.kind = 'directory' AND NOT EXISTS (SELECT 1 FROM issue WHERE path = v.path)))
                    """ : "0";
            try (var statement = connection.createStatement();
                 var result = statement.executeQuery("""
                     SELECT job_id, input_path, output_path, jpeg_quality, video_quality, job_limit, state, profile_version,
                            source_bytes, engine_version, created_at, %s, %s AS pause_requested, %s AS jpeg_progressive,
                            %s AS compress_images, %s AS compress_documents,
                            (SELECT COUNT(*) FROM task) AS files,
                            (SELECT COUNT(*) FROM issue) + %s AS issues,
                            (SELECT COUNT(*) FROM task WHERE state = 'copied') AS copied,
                            (SELECT COUNT(*) FROM task WHERE state = 'failed') AS errors,
                            (SELECT COUNT(*) FROM task WHERE state = 'queued') + %s AS queued,
                            (SELECT COUNT(*) FROM task WHERE state IN ('staging', 'publishing', 'publishing_image')) + %s AS active,
                            (SELECT COUNT(*) FROM task WHERE state = 'archived') AS archived,
                            (SELECT COUNT(*) FROM task WHERE state = 'optimized') AS optimized,
                            (SELECT COALESCE(SUM(size), 0) FROM task
                             WHERE state IN ('copied', 'archived', 'optimized')) AS processed_bytes,
                            (SELECT COALESCE(SUM(%s), 0) FROM task WHERE state IN ('copied', 'optimized')) + %s AS result_bytes
                     FROM job WHERE singleton = 1
                     """.formatted(tokenColumn, pauseRequested, progressive, images, documents, verificationIssues,
                             zipQueued, zipActivity, fileBytes, zipBytes))) {
                if (!result.next()) {
                    throw new IOException("В журнале отсутствует сохранённое задание.");
                }
                Path output = Path.of(result.getString("output_path"));
                if (!output.equals(workspace.destination())) {
                    throw new IOException("Журнал относится к другой папке назначения.");
                }
                var compression = new CompressionSettings(nullableInt(result, "jpeg_quality"),
                        CompressionSettings.VideoQuality.valueOf(result.getString("video_quality")),
                        result.getBoolean("jpeg_progressive"), result.getBoolean("compress_images"),
                        result.getBoolean("compress_documents"));
                return new Snapshot(result.getString("job_id"), Path.of(result.getString("input_path")), output, compression,
                        new Parallelism(nullableInt(result, "job_limit")), result.getString("state"),
                        result.getLong("source_bytes"), result.getInt("files"), result.getInt("issues"),
                        result.getInt("copied"), result.getInt("errors"), result.getLong("processed_bytes"),
                        result.getString("engine_version"), Instant.parse(result.getString("created_at")),
                        result.getString("run_token"), result.getInt("queued"), result.getInt("active"),
                        Files.isRegularFile(workspace.report(), NOFOLLOW_LINKS) ? Optional.of(workspace.report()) : Optional.empty(),
                        tools, result.getInt("archived"), result.getInt("optimized"), result.getLong("result_bytes"),
                        result.getBoolean("pause_requested"), result.getInt("profile_version"));
            }
        }
    }

    private static Map<String, String> readTools(Connection connection) throws SQLException {
        var tools = new LinkedHashMap<String, String>();
        try (var statement = connection.createStatement();
             var rows = statement.executeQuery("SELECT name, version FROM tool ORDER BY name")) {
            while (rows.next()) {
                tools.put(rows.getString(1), rows.getString(2));
            }
        }
        return Map.copyOf(tools);
    }

    private static void insertTools(Connection connection, Map<String, String> versions) throws SQLException {
        try (var statement = connection.prepareStatement("INSERT INTO tool (name, version) VALUES (?, ?)")) {
            for (var entry : versions.entrySet()) {
                statement.setString(1, entry.getKey());
                statement.setString(2, entry.getValue());
                statement.executeUpdate();
            }
        }
    }

    private static OptionalInt nullableInt(ResultSet result, String name) throws SQLException {
        int value = result.getInt(name);
        return result.wasNull() ? OptionalInt.empty() : OptionalInt.of(value);
    }

    private static void createSchema(Connection connection) throws SQLException {
        try (var statement = connection.createStatement()) {
            statement.execute("PRAGMA user_version = " + SCHEMA_VERSION);
            statement.execute("""
                    CREATE TABLE job (
                        singleton INTEGER PRIMARY KEY CHECK (singleton = 1),
                        job_id TEXT NOT NULL,
                        input_path TEXT NOT NULL,
                        output_path TEXT NOT NULL,
                        jpeg_quality INTEGER,
                        video_quality TEXT NOT NULL,
                        job_limit INTEGER,
                        engine_version TEXT NOT NULL,
                        profile_version INTEGER NOT NULL,
                        state TEXT NOT NULL,
                        source_bytes INTEGER NOT NULL,
                        created_at TEXT NOT NULL,
                        run_token TEXT,
                        pause_token TEXT,
                        overwrite_existing INTEGER NOT NULL DEFAULT 0,
                        jpeg_progressive INTEGER NOT NULL DEFAULT 1,
                        compress_images INTEGER NOT NULL DEFAULT 1,
                        compress_documents INTEGER NOT NULL DEFAULT 1
                    )
                    """);
            statement.execute("""
                    CREATE TABLE task (
                        ordinal INTEGER PRIMARY KEY,
                        input_path TEXT NOT NULL UNIQUE,
                        output_path TEXT NOT NULL UNIQUE,
                        size INTEGER NOT NULL,
                        modified TEXT NOT NULL,
                        category TEXT NOT NULL,
                        state TEXT NOT NULL DEFAULT 'queued',
                        output_hash TEXT,
                        error_code TEXT,
                        result_bytes INTEGER,
                        mov_output_path TEXT
                    )
                    """);
            statement.execute("CREATE INDEX task_queue ON task (state, ordinal)");
            statement.execute("CREATE TABLE directory (ordinal INTEGER PRIMARY KEY, path TEXT NOT NULL UNIQUE)");
            statement.execute("CREATE TABLE issue (ordinal INTEGER PRIMARY KEY, path TEXT NOT NULL UNIQUE, reason TEXT NOT NULL)");
            statement.execute("CREATE TABLE tool (name TEXT PRIMARY KEY, version TEXT NOT NULL)");
            ZipJournal.createSchema(statement);
            OutputVerification.createSchema(statement);
        }
    }

    private static void insertJob(Connection connection, ArchivePlan plan, CompressionSettings compression,
                                  Parallelism jobs, String version, boolean overwriteExisting) throws SQLException {
        try (var insert = connection.prepareStatement("""
                INSERT INTO job (singleton, job_id, input_path, output_path, jpeg_quality, video_quality,
                                 job_limit, engine_version, profile_version, state, source_bytes, created_at, overwrite_existing,
                                 jpeg_progressive, compress_images, compress_documents)
                VALUES (1, ?, ?, ?, ?, ?, ?, ?, 2, 'planned', ?, ?, ?, ?, ?, ?)
                """)) {
            insert.setString(1, UUID.randomUUID().toString());
            insert.setString(2, plan.paths().input().toString());
            insert.setString(3, plan.paths().output().toString());
            insert.setObject(4, compression.jpegQuality().isPresent() ? compression.jpegQuality().getAsInt() : null);
            insert.setString(5, compression.videoQuality().name());
            insert.setObject(6, jobs.limit().isPresent() ? jobs.limit().getAsInt() : null);
            insert.setString(7, version);
            insert.setLong(8, plan.sourceBytes());
            insert.setString(9, Instant.now().toString());
            insert.setBoolean(10, overwriteExisting);
            insert.setBoolean(11, compression.jpegProgressive());
            insert.setBoolean(12, compression.compressImages());
            insert.setBoolean(13, compression.compressDocuments());
            insert.executeUpdate();
        }
    }

    private static void insertPlan(Connection connection, ArchivePlan plan) throws SQLException {
        try (var directories = connection.prepareStatement("INSERT INTO directory (path) VALUES (?)");
             var tasks = connection.prepareStatement("""
                     INSERT INTO task (input_path, output_path, size, modified, category) VALUES (?, ?, ?, ?, ?)
                     """);
             var issues = connection.prepareStatement("INSERT INTO issue (path, reason) VALUES (?, ?)")) {
            for (Path directory : plan.directories()) {
                directories.setString(1, directory.toString());
                directories.executeUpdate();
            }
            for (var task : plan.files()) {
                tasks.setString(1, task.relativePath().toString());
                tasks.setString(2, task.outputPath().toString());
                tasks.setLong(3, task.size());
                tasks.setString(4, task.modified().toString());
                tasks.setString(5, task.category().name());
                tasks.executeUpdate();
            }
            for (var issue : plan.issues()) {
                issues.setString(1, issue.relativePath().toString());
                issues.setString(2, issue.reason().name());
                issues.executeUpdate();
            }
        }
    }
}
