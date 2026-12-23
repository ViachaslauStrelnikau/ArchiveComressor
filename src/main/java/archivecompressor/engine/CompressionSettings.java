package archivecompressor.engine;

import java.util.Objects;
import java.util.OptionalInt;

public record CompressionSettings(OptionalInt jpegQuality, VideoQuality videoQuality, boolean jpegProgressive,
                                  boolean compressImages, boolean compressDocuments) {
    public static final int MIN_JPEG_QUALITY = 70;
    public static final int MAX_JPEG_QUALITY = 100;
    public static final CompressionSettings DEFAULT = new CompressionSettings(OptionalInt.of(80), VideoQuality.HIGH);

    public CompressionSettings(OptionalInt jpegQuality, VideoQuality videoQuality) {
        this(jpegQuality, videoQuality, true);
    }

    public CompressionSettings(OptionalInt jpegQuality, VideoQuality videoQuality, boolean jpegProgressive) {
        this(jpegQuality, videoQuality, jpegProgressive, true, true);
    }

    public CompressionSettings {
        Objects.requireNonNull(jpegQuality);
        Objects.requireNonNull(videoQuality);
        if (jpegQuality.isPresent()) {
            int quality = jpegQuality.getAsInt();
            if (quality < MIN_JPEG_QUALITY || quality > MAX_JPEG_QUALITY) {
                throw new IllegalArgumentException("Invalid JPEG quality: " + quality);
            }
        }
    }

    public enum VideoQuality {
        ORIGINAL, MAXIMUM, HIGH, COMPACT, FAST
    }
}
