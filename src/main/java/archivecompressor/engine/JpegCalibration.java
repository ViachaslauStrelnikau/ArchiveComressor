package archivecompressor.engine;

import java.awt.image.BufferedImage;
import java.io.BufferedOutputStream;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.function.Consumer;
import java.util.regex.Pattern;

import static java.nio.file.LinkOption.NOFOLLOW_LINKS;
import static java.nio.file.StandardCopyOption.ATOMIC_MOVE;
import static java.nio.file.StandardCopyOption.REPLACE_EXISTING;
import static java.nio.file.StandardOpenOption.WRITE;

final class JpegCalibration {
    static final int QUALITY = 80;
    private static final List<Integer> QUALITIES = List.of(80, 82, 84);
    private static final double SCORE_FLOOR = 79.15;
    private static final String ENCODER_SHA256 = "f89af03898d066662e1715a4491ff2c81403f776cc88359020e5f7a1ea9f64c7";
    private static final String METRIC_SHA256 = "6992794debd26006dfd38b5a1d55e8b540da445d56113ad377b6443f7c97db20";
    private static final Pattern SCORE = Pattern.compile("-?[0-9]+(?:\\.[0-9]+)?(?:[eE][+-]?[0-9]+)?");
    private static final Duration TIMEOUT = Duration.ofMinutes(10);

    record Measured(int quality, long bytes, double score) {}

    private final Path encoder;
    private final Path metric;

    private JpegCalibration(Path encoder, Path metric) {
        this.encoder = encoder;
        this.metric = metric;
    }

    static JpegCalibration open(Path encoder, Path metric) throws IOException {
        if (!matches(encoder, true) || !matches(metric, false)) {
            throw new IOException("Сборки кодировщика и метрики отличаются от калибровочных.");
        }
        return new JpegCalibration(encoder, metric);
    }

    static boolean matches(Path executable, boolean encoder) throws IOException {
        return executable.isAbsolute() && VerifiedCopy.hash(executable).equals(encoder ? ENCODER_SHA256 : METRIC_SHA256);
    }

    Optional<Measured> measure(Path copy, Path work) throws IOException {
        return measure(copy, work, null, unused -> {});
    }

    Optional<LosslessImage.Result> prepare(Path input, ArchivePlan.FileTask file, Path temporary, Consumer<String> progress)
            throws IOException {
        Path work = Files.createTempDirectory(scratchRoot(input, temporary.getParent()), "jpeg-input-");
        Path verified = work.resolve("input.jpg");
        Path chosen = work.resolve("best.jpg");
        Path staged = LosslessImage.candidatePath(temporary);
        try {
            CandidateFile candidate;
            try {
                progress.accept("jpeg_prepare");
                String sourceHash = VerifiedCopy.stage(input, file, verified);
                var measured = measure(verified, work, chosen, progress);
                if (measured.isEmpty()) {
                    return Optional.empty();
                }
                progress.accept("jpeg_verify_output");
                if (!sourceHash.equals(VerifiedCopy.sourceHash(input, file))) {
                    throw new VerifiedCopy.CopyFailure("source_changed", input.resolve(file.relativePath()));
                }
                Files.copy(chosen, staged);
                Files.setLastModifiedTime(staged, file.modified());
                try (var stored = FileChannel.open(staged, WRITE, NOFOLLOW_LINKS)) {
                    stored.force(true);
                }
                candidate = CandidateFile.inspect(staged);
                if (candidate.bytes() != measured.get().bytes() || !candidate.sha256().equals(VerifiedCopy.hash(chosen))) {
                    throw new VerifiedCopy.CopyFailure("candidate_changed", staged);
                }
            } finally {
                Files.deleteIfExists(chosen);
                Files.deleteIfExists(verified);
                Files.delete(work);
            }
            Files.move(staged, temporary, ATOMIC_MOVE, REPLACE_EXISTING);
            return Optional.of(new LosslessImage.Result(candidate.sha256(), candidate.bytes()));
        } finally {
            Files.deleteIfExists(staged);
        }
    }

    static Path scratchRoot(Path input, Path stage) throws IOException {
        // CreateProcess on Windows rejects a working directory longer than MAX_PATH.
        if (!System.getProperty("os.name").startsWith("Windows") || stage.toString().length() <= 190) {
            return stage;
        }
        Path systemTemp = Path.of(System.getProperty("java.io.tmpdir")).toRealPath();
        if (systemTemp.startsWith(input) || systemTemp.toString().length() > 190) {
            throw new VerifiedCopy.CopyFailure("jpeg_scratch_unavailable", stage);
        }
        return systemTemp;
    }

    private Optional<Measured> measure(Path copy, Path work, Path chosen, Consumer<String> progress)
            throws IOException {
        List<String> metadata = ImageMetadata.jpeg(copy);
        var sourceHeader = JpegMarkers.source(copy);
        if (!sourceHeader.color()) {
            throw new VerifiedCopy.CopyFailure("jpeg_unsupported_color", copy);
        }
        BufferedImage original = LosslessImage.decode(copy, true);
        long sourceBytes = Files.size(copy);
        long pixels = (long) original.getWidth() * original.getHeight();
        long remaining = Files.getFileStore(work).getUsableSpace() - 8 * pixels;
        if (remaining < 0 || remaining / 4 < sourceBytes) {
            throw new VerifiedCopy.CopyFailure("jpeg_insufficient_temporary_space", copy);
        }
        Path scratch = Files.createTempDirectory(work, "jpeg-metric-");
        Path stagedSource = scratch.resolve("source.jpg");
        Path reference = scratch.resolve("reference.ppm");
        Path encoded = scratch.resolve("encoded.jpg");
        Path candidate = scratch.resolve("candidate.jpg");
        Path normalized = scratch.resolve("candidate.ppm");
        try {
            Files.copy(copy, stagedSource);
            normalize(original, sourceHeader.orientation(), reference);
            Measured best = null;
            for (int quality : QUALITIES) {
                progress.accept("jpeg_encode_" + quality);
                var result = ToolProcess.run(encoder, List.of("source.jpg", "encoded.jpg", "-q", String.valueOf(quality)), scratch, TIMEOUT);
                if (result.exitCode() != 0) {
                    throw new VerifiedCopy.CopyFailure("jpeg_encoder_failed", copy);
                }
                try {
                    JpegMarkers.restore(sourceHeader, encoded, candidate);
                    long bytes = Files.size(candidate);
                    if (!smallEnough(sourceBytes, bytes) || best != null && bytes >= best.bytes()
                            || !metadata.equals(ImageMetadata.jpeg(candidate))) {
                        continue;
                    }
                    var decoded = LosslessImage.decode(candidate, true);
                    if (original.getWidth() != decoded.getWidth() || original.getHeight() != decoded.getHeight()) {
                        continue;
                    }
                    progress.accept("jpeg_quality_" + quality);
                    normalize(decoded, sourceHeader.orientation(), normalized);
                    var comparison = ToolProcess.run(metric, List.of("reference.ppm", "candidate.ppm"), scratch, TIMEOUT);
                    if (comparison.exitCode() != 0 || comparison.stdout().truncated()) {
                        throw new VerifiedCopy.CopyFailure("jpeg_metric_failed", copy);
                    }
                    double score = parseScore(comparison.stdout().text());
                    if (acceptable(sourceBytes, bytes, score)) {
                        best = new Measured(quality, bytes, score);
                        if (chosen != null) {
                            Files.move(candidate, chosen, REPLACE_EXISTING);
                            return Optional.of(best);
                        }
                    }
                } finally {
                    Files.deleteIfExists(encoded);
                    Files.deleteIfExists(candidate);
                    Files.deleteIfExists(normalized);
                }
            }
            return Optional.ofNullable(best);
        } finally {
            Files.deleteIfExists(stagedSource);
            Files.deleteIfExists(reference);
            Files.deleteIfExists(encoded);
            Files.delete(scratch);
        }
    }

    static boolean acceptable(long source, long candidate, double score) {
        return smallEnough(source, candidate) && Double.isFinite(score) && score >= SCORE_FLOOR && score <= 100;
    }

    private static boolean smallEnough(long source, long candidate) {
        return source > 0 && candidate > 0 && candidate <= source - Math.ceilDiv(source, 10);
    }

    static double parseScore(String stdout) throws IOException {
        String text = stdout.strip();
        if (!SCORE.matcher(text).matches()) {
            throw new IOException("Утилита не вернула единственный балл SSIMULACRA2.");
        }
        return Double.parseDouble(text);
    }

    static void normalize(BufferedImage original, int orientation, Path output) throws IOException {
        int width = original.getWidth();
        int height = original.getHeight();
        boolean rotated = orientation >= 5;
        int rowWidth = rotated ? height : width;
        int rows = rotated ? width : height;
        boolean reverse = orientation == 2 || orientation == 3 || orientation == 6 || orientation == 7;
        int[] pixels = new int[rowWidth];
        byte[] rgb = new byte[rowWidth * 3];
        // P6 stores the same 8-bit sRGB samples without a PNG compression pass.
        try (var stream = new BufferedOutputStream(Files.newOutputStream(output))) {
            stream.write(("P6\n" + rowWidth + " " + rows + "\n255\n").getBytes(StandardCharsets.US_ASCII));
            for (int y = 0; y < rows; y++) {
                if (Thread.currentThread().isInterrupted()) {
                    throw new InterruptedIOException("JPEG normalization interrupted");
                }
                if (rotated) {
                    int column = orientation >= 7 ? width - 1 - y : y;
                    original.getRGB(column, 0, 1, height, pixels, 0, 1);
                } else {
                    int row = orientation >= 3 ? height - 1 - y : y;
                    original.getRGB(0, row, width, 1, pixels, 0, width);
                }
                for (int x = 0; x < rowWidth; x++) {
                    int pixel = pixels[reverse ? rowWidth - 1 - x : x];
                    rgb[3 * x] = (byte) (pixel >>> 16);
                    rgb[3 * x + 1] = (byte) (pixel >>> 8);
                    rgb[3 * x + 2] = (byte) pixel;
                }
                stream.write(rgb);
            }
        }
    }
}
