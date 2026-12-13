package archivecompressor.engine;

import java.nio.file.Path;

public sealed interface JobEvent {
    String jobId();

    record PlanReady(String jobId, int files, long sourceBytes, long requiredBytes) implements JobEvent {}

    record Started(String jobId, int queued) implements JobEvent {}

    record Progress(String jobId, long taskId, Path relativePath, String stage, int percent, long bytes, long totalBytes)
            implements JobEvent {
        Progress(String jobId, long taskId, Path relativePath, String stage, int percent) {
            this(jobId, taskId, relativePath, stage, percent, -1, -1);
        }
    }

    record Finished(String jobId, long taskId, Path relativePath, String outcome, String errorCode) implements JobEvent {}

    record Pausing(String jobId) implements JobEvent {}

    record WaitingForMemory(String jobId) implements JobEvent {}
}
