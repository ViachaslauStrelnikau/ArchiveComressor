package archivecompressor.engine;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

class CopyControlTest {
    private static final Parallelism SINGLE = new Parallelism(OptionalInt.of(1));
    @TempDir
    Path temporary;
    private Path input;
    private Path output;

    @BeforeEach
    void setUp() throws Exception {
        assumeTrue(System.getProperty("os.name").startsWith("Windows"));
        assumeTrue(Files.getFileStore(temporary).type().equalsIgnoreCase("NTFS"));
        input = Files.createDirectory(temporary.resolve("source"));
        output = temporary.resolve("output");
        Files.writeString(input.resolve("first.txt"), "first");
        Files.writeString(input.resolve("second.txt"), "second");
    }

    @Test
    void pausesAfterActiveCopyAndResumesRemainingQueueWithUpdatedLimit() throws Exception {
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var copy = new CopyJob((root, file, part) -> {
            entered.countDown();
            await(release);
            return VerifiedCopy.stage(root, file, part);
        }, path -> Long.MAX_VALUE);
        try (var processes = Executors.newFixedThreadPool(2)) {
            try {
                var running = processes.submit(() -> copy.start(input, output, CompressionSettings.DEFAULT, SINGLE, "test"));
                assertTrue(entered.await(10, TimeUnit.SECONDS));
                assertEquals(1, JobJournal.status(output).active());
                assertEquals(1, JobJournal.status(output).queued());
                var pause = processes.submit(() -> JobControl.pause(output));
                assertTimeoutPreemptively(Duration.ofSeconds(10), () -> {
                    while (!JobJournal.status(output).state().equals("pausing")) {
                        Thread.sleep(25);
                    }
                });
                assertTrue(JobJournal.status(output).pauseRequested());
                release.countDown();
                assertEquals("paused", pause.get(10, TimeUnit.SECONDS).state());
                assertEquals("paused", running.get(10, TimeUnit.SECONDS).state());
            } finally {
                release.countDown();
            }
        }
        assertEquals(1, JobJournal.status(output).copied());
        assertEquals("paused", JobControl.pause(output).state());
        assertFalse(Files.exists(output.resolve("second.txt")));
        var existing = assertThrows(IOException.class, () -> JobControl.checkNewDestination(output));
        assertTrue(existing.getMessage().contains("Продолжить"));
        var workspace = JobWorkspace.forDestination(output);
        assertTrue(Files.exists(workspace.journal()));

        var revised = new Parallelism(OptionalInt.of(2));
        var done = copy.resume(output, Optional.of(revised), new CopyJob.Cancellation());
        assertEquals("completed", done.state());
        assertEquals(revised, done.jobs());
        assertEquals(2, done.copied());
        assertFalse(Files.exists(workspace.serviceDirectory()));
    }

    @Test
    void pausesWhenNoTaskFitsAndCanResumeWithAvailableSpace() throws Exception {
        var exhausted = new CopyJob(VerifiedCopy::stage, path -> 0);

        var paused = exhausted.start(input, output, CompressionSettings.DEFAULT, Parallelism.AUTO, "test");

        assertEquals("paused", paused.state());
        assertEquals(2, paused.queued());
        assertEquals(0, paused.copied());
        assertEquals(2, new CopyJob().resume(output).copied());
    }

    @Test
    void stopsAnActiveCopyAndReturnsIncompleteWorkToQueue() throws Exception {
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var cancellation = new CopyJob.Cancellation();
        var engine = new CopyJob((root, file, part) -> {
            Files.writeString(part, "incomplete");
            entered.countDown();
            await(release);
            return "invalid";
        }, path -> Long.MAX_VALUE);
        try (var processes = Executors.newSingleThreadExecutor()) {
            try {
                var running = processes.submit(() -> engine.start(input, output, CompressionSettings.DEFAULT,
                        SINGLE, "test", cancellation));
                assertTrue(entered.await(10, TimeUnit.SECONDS));
                cancellation.stop();
                var stopped = running.get(10, TimeUnit.SECONDS);
                assertEquals("stopped", stopped.state());
                assertEquals(2, stopped.queued());
                assertEquals(0, stopped.active());
                assertFalse(Files.exists(output.resolve("first.txt")));
            } finally {
                release.countDown();
            }
        }
        assertEquals(2, new CopyJob().resume(output).copied());
    }

    private static void await(CountDownLatch latch) throws InterruptedIOException {
        try {
            if (!latch.await(10, TimeUnit.SECONDS)) {
                throw new InterruptedIOException("Test gate timed out");
            }
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new InterruptedIOException("Test gate interrupted");
        }
    }
}
