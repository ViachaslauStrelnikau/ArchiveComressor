package archivecompressor.engine;

import com.sun.management.OperatingSystemMXBean;

import java.lang.management.ManagementFactory;
import java.util.function.LongSupplier;

final class ImageMemoryBudget {
    private static final long MIB = 1024L * 1024;
    private static final long DESKTOP_RESERVE = 1536 * MIB;

    record Cost(long heap, long system) {
        static Cost forImage(long pixels, boolean jpeg, boolean checksQuality) {
            long heap = 8 * MIB + pixels * (jpeg ? 8 : 16);
            // SSIMULACRA2 builds full-resolution buffers and a multiscale representation.
            long system = checksQuality ? 64 * MIB + pixels * 104 : heap + 32 * MIB + pixels * 16;
            return new Cost(heap, system);
        }
    }

    private final long heapBudget;
    private final LongSupplier freeMemory;
    private long systemBudget;
    private long reservedHeap;
    private long reservedSystem;

    static ImageMemoryBudget system() {
        var bean = ManagementFactory.getOperatingSystemMXBean();
        return new ImageMemoryBudget(Runtime.getRuntime().maxMemory(),
                bean instanceof OperatingSystemMXBean os ? os::getFreeMemorySize : () -> -1);
    }

    ImageMemoryBudget(long maxHeap, LongSupplier freeMemory) {
        this.heapBudget = maxHeap - Math.min(256 * MIB, maxHeap / 4);
        this.freeMemory = freeMemory;
    }

    boolean tryReserve(Cost cost) {
        if (cost.heap() > heapBudget - reservedHeap) {
            return false;
        }
        long free = freeMemory.getAsLong();
        if (free < 0) {
            if (reservedSystem != 0) {
                return false;
            }
        } else {
            long available = Math.max(0, free - DESKTOP_RESERVE);
            if (reservedSystem == 0) {
                systemBudget = available;
            }
            // Check live pressure and also reserve capacity for workers which have not allocated yet.
            if (cost.system() > available || cost.system() > systemBudget - reservedSystem) {
                return false;
            }
        }
        reservedHeap += cost.heap();
        reservedSystem += cost.system();
        return true;
    }

    void release(Cost cost) {
        reservedHeap -= cost.heap();
        reservedSystem -= cost.system();
    }
}
