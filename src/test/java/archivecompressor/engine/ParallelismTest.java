package archivecompressor.engine;

import org.junit.jupiter.api.Test;

import java.util.OptionalInt;

import static org.junit.jupiter.api.Assertions.assertEquals;

class ParallelismTest {
    @Test
    void autoUsesAllAvailableLogicalProcessorsWithinTheMemoryBudget() {
        long mib = 1024 * 1024;
        assertEquals(24, Parallelism.AUTO.workers(24, 1024 * mib, 32 * mib));
        assertEquals(4, Parallelism.AUTO.workers(24, 128 * mib, 32 * mib));
        assertEquals(1, Parallelism.AUTO.workers(24, 16 * mib, 32 * mib));
        assertEquals(3, new Parallelism(OptionalInt.of(3)).workers(24, 1024 * mib, 32 * mib));
    }
}
