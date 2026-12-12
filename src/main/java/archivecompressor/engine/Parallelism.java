package archivecompressor.engine;

import java.util.OptionalInt;

public record Parallelism(OptionalInt limit) {
    public static final Parallelism AUTO = new Parallelism(OptionalInt.empty());

    public Parallelism {
        if (limit.isPresent() && limit.getAsInt() <= 0) {
            throw new IllegalArgumentException("The job limit must be positive");
        }
    }
}
