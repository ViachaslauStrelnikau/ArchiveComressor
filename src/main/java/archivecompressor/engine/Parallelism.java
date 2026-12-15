package archivecompressor.engine;

import java.util.OptionalInt;

public record Parallelism(OptionalInt limit) {
    public static final Parallelism AUTO = new Parallelism(OptionalInt.empty());

    public Parallelism {
        if (limit.isPresent() && limit.getAsInt() <= 0) {
            throw new IllegalArgumentException("The job limit must be positive");
        }
    }

    int workers(long memoryPerWorker) {
        return workers(Runtime.getRuntime().availableProcessors(), Runtime.getRuntime().maxMemory(), memoryPerWorker);
    }

    static int videoThreads(int processors) {
        return Math.max(1, processors - 1);
    }

    static int videoSlots(int workers, int cpu, long freeBytes) {
        return workers >= 2 && cpu >= 8 && freeBytes >= 6L * 1024 * 1024 * 1024 ? 2 : 1;
    }

    int workers(int processors, long heap, long memoryPerWorker) {
        int cpu = Math.min(videoThreads(processors), limit.orElse(Integer.MAX_VALUE));
        return (int) Math.min(cpu, Math.max(1, heap / memoryPerWorker));
    }
}
