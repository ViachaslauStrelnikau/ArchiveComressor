package archivecompressor.engine;

import org.junit.jupiter.api.Test;

import java.util.OptionalInt;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ParallelismTest {
    @Test
    void allowsTwoVideoJobsOnlyWithEnoughMemoryAndCpu() {
        long sixGiB = 6L * 1024 * 1024 * 1024;
        assertEquals(2, Parallelism.videoSlots(2, 23, sixGiB));
        assertEquals(1, Parallelism.videoSlots(1, 23, sixGiB));
        assertEquals(1, Parallelism.videoSlots(2, 7, sixGiB));
        assertEquals(1, Parallelism.videoSlots(2, 23, sixGiB - 1));
    }

    @Test
    void leavesOneLogicalProcessorFreeForVideo() {
        assertEquals(1, Parallelism.videoThreads(1));
        assertEquals(1, Parallelism.videoThreads(2));
        assertEquals(23, Parallelism.videoThreads(24));
    }

    @Test
    void automaticAndExplicitLimitsLeaveOneLogicalProcessorFreeWhenPossible() {
        long mib = 1024 * 1024;
        assertEquals(23, Parallelism.AUTO.workers(24, 1024 * mib, 32 * mib));
        assertEquals(23, new Parallelism(OptionalInt.of(24)).workers(24, 1024 * mib, 32 * mib));
        assertEquals(1, Parallelism.AUTO.workers(1, 1024 * mib, 32 * mib));
        assertEquals(4, Parallelism.AUTO.workers(24, 128 * mib, 32 * mib));
        assertEquals(1, Parallelism.AUTO.workers(24, 16 * mib, 32 * mib));
        assertEquals(3, new Parallelism(OptionalInt.of(3)).workers(24, 1024 * mib, 32 * mib));
    }

    @Test
    void jpegBudgetCanReachCpuLimitWithThePackagedHeapAndSufficientSystemMemory() {
        long mib = 1024L * 1024;
        var budget = new ImageMemoryBudget(2560 * mib, () -> 32_768 * mib);
        var photo = ImageMemoryBudget.Cost.forImage(12_000_000, true, true);
        for (int i = 0; i < 23; i++) {
            assertTrue(budget.tryReserve(photo));
        }
        assertFalse(budget.tryReserve(photo));
        budget.release(photo);
        assertTrue(budget.tryReserve(photo));
    }

    @Test
    void jpegBudgetTracksLiveMemoryAndReservesSpaceForWorkersStillStarting() {
        long gib = 1024L * 1024 * 1024;
        var free = new AtomicLong(5 * gib);
        var budget = new ImageMemoryBudget(2560 * 1024L * 1024, free::get);
        var large = ImageMemoryBudget.Cost.forImage(34_000_000, true, true);
        var photo = ImageMemoryBudget.Cost.forImage(12_000_000, true, true);
        assertTrue(budget.tryReserve(large));
        assertFalse(budget.tryReserve(photo));
        budget.release(large);

        assertTrue(budget.tryReserve(photo));
        free.set(2 * gib);
        assertFalse(budget.tryReserve(photo));
        budget.release(photo);
        assertFalse(budget.tryReserve(photo));
        free.set(6 * gib);
        assertTrue(budget.tryReserve(photo));
    }

    @Test
    void missingSystemMemoryInformationAllowsOneImageAtATime() {
        var budget = new ImageMemoryBudget(2560 * 1024L * 1024, () -> -1);
        var photo = ImageMemoryBudget.Cost.forImage(12_000_000, true, true);
        assertTrue(budget.tryReserve(photo));
        assertFalse(budget.tryReserve(photo));
        budget.release(photo);
        assertTrue(budget.tryReserve(photo));
    }
}
