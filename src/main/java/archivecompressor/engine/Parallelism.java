package archivecompressor.engine;

import java.util.OptionalInt;

public record Parallelism(OptionalInt limit) {
    public static final Parallelism AUTO = new Parallelism(OptionalInt.empty());
    private static final long IMAGE_HEAP_PER_WORKER = 768L * 1024 * 1024;
    private static final int AUTO_IMAGE_LIMIT = 4;

    public Parallelism {
        if (limit.isPresent() && limit.getAsInt() <= 0) {
            throw new IllegalArgumentException("The job limit must be positive");
        }
    }

    int workers(long memoryPerWorker) {
        return workers(Runtime.getRuntime().availableProcessors(), Runtime.getRuntime().maxMemory(), memoryPerWorker);
    }

    int workers(int processors, long heap, long memoryPerWorker) {
        int cpu = Math.min(processors, limit.orElse(processors));
        return (int) Math.min(cpu, Math.max(1, heap / memoryPerWorker));
    }

    int imageWorkers() {
        return imageWorkers(Runtime.getRuntime().availableProcessors(), Runtime.getRuntime().maxMemory());
    }

    int imageWorkers(int processors, long heap) {
        int cpuBudget = Math.max(1, processors - 2);
        int autoBudget = Math.min(AUTO_IMAGE_LIMIT, Math.max(1, cpuBudget / 2));
        return Math.min(limit.orElse(autoBudget), workers(cpuBudget, heap, IMAGE_HEAP_PER_WORKER));
    }
}
