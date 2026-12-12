package archivecompressor.engine;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import static java.nio.file.LinkOption.NOFOLLOW_LINKS;

final class ToolProcess {
    static final int LOG_LIMIT = 64 * 1024;
    record Output(String text, boolean truncated) {}
    record Result(int exitCode, Output stdout, Output stderr) {}

    static Result run(Path executable, List<String> arguments, Path directory, Duration timeout) throws IOException {
        if (!executable.isAbsolute() || !Files.isRegularFile(executable, NOFOLLOW_LINKS)) {
            throw new IOException("Недоступен исполняемый файл: " + executable);
        }
        var command = new ArrayList<String>(arguments.size() + 1);
        command.add(executable.toString());
        command.addAll(arguments);
        Process process = new ProcessBuilder(command).directory(directory.toFile()).start();
        long deadline = System.nanoTime() + timeout.toNanos();
        try (var readers = Executors.newVirtualThreadPerTaskExecutor()) {
            boolean finished = false;
            try {
                var stdout = readers.submit(() -> read(process.getInputStream()));
                var stderr = readers.submit(() -> read(process.getErrorStream()));
                process.getOutputStream().close();
                if (!process.waitFor(Math.max(0, deadline - System.nanoTime()), TimeUnit.NANOSECONDS)) {
                    throw new TimeoutException();
                }
                var result = new Result(process.exitValue(), drain(stdout, deadline), drain(stderr, deadline));
                finished = true;
                return result;
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                throw new InterruptedIOException("Остановлена утилита: " + executable.getFileName());
            } catch (TimeoutException ex) {
                throw new IOException("Превышено время работы утилиты: " + executable.getFileName(), ex);
            } finally {
                if (!finished) {
                    terminate(process);
                }
            }
        }
    }

    private static Output drain(Future<Output> stream, long deadline) throws IOException, InterruptedException, TimeoutException {
        try {
            return stream.get(Math.max(0, deadline - System.nanoTime()), TimeUnit.NANOSECONDS);
        } catch (ExecutionException ex) {
            throw new IOException("Не удалось прочитать вывод утилиты.", ex.getCause());
        }
    }

    private static Output read(InputStream stream) throws IOException {
        try (stream) {
            var data = new ByteArrayOutputStream();
            byte[] buffer = new byte[8192];
            boolean truncated = false;
            for (int count; (count = stream.read(buffer)) != -1;) {
                int keep = Math.min(LOG_LIMIT - data.size(), count);
                data.write(buffer, 0, keep);
                truncated |= keep < count;
            }
            return new Output(data.toString(StandardCharsets.UTF_8), truncated);
        }
    }

    private static void terminate(Process process) {
        List<ProcessHandle> children = process.descendants().toList();
        process.destroyForcibly();
        children.forEach(ProcessHandle::destroyForcibly);
        process.onExit().completeOnTimeout(process, 5, TimeUnit.SECONDS).join();
        closeQuietly(process.getInputStream());
        closeQuietly(process.getErrorStream());
    }

    private static void closeQuietly(InputStream stream) {
        try {
            stream.close();
        } catch (IOException ignored) {
            // The process has been stopped.
        }
    }
}
