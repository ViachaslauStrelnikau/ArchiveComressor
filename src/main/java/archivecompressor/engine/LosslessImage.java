package archivecompressor.engine;

import javax.imageio.ImageIO;
import javax.imageio.ImageReader;
import javax.imageio.stream.FileImageInputStream;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

import static archivecompressor.engine.NativeTools.Tool.JPEGTRAN;
import static archivecompressor.engine.NativeTools.Tool.OXIPNG;
import static java.nio.file.LinkOption.NOFOLLOW_LINKS;
import static java.nio.file.StandardOpenOption.WRITE;

final class LosslessImage {
    record Result(String hash, long bytes) {}

    private final Map<NativeTools.Tool, Path> binaries;

    private LosslessImage(Map<NativeTools.Tool, Path> binaries) {
        this.binaries = binaries;
    }

    static LosslessImage configured(Map<String, String> versions) throws InterruptedIOException {
        Path directory = NativeTools.configuredDirectory();
        var binaries = new EnumMap<NativeTools.Tool, Path>(NativeTools.Tool.class);
        for (var tool : List.of(JPEGTRAN, OXIPNG)) {
            String expected = versions.get(tool.key);
            if (expected != null && !expected.equals(NativeTools.UNAVAILABLE) && expected.equals(NativeTools.probe(directory, tool))) {
                binaries.put(tool, directory.resolve(tool.executable));
            }
        }
        return new LosslessImage(binaries);
    }

    Result prepare(Path input, ArchivePlan.FileTask file, Path temporary, boolean jpeg, Consumer<String> progress)
            throws IOException {
        progress.accept("image_prepare_lossless");
        Path tool = binaries.get(jpeg ? JPEGTRAN : OXIPNG);
        if (tool == null) {
            throw new VerifiedCopy.CopyFailure("image_tool_unavailable", file.relativePath());
        }
        Path source = VerifiedCopy.destination(input, file.relativePath(), false);
        String before = VerifiedCopy.sourceHash(input, file);
        Path stagedSource = sourcePath(temporary, jpeg);
        CandidateFile best;
        try {
            if (!before.equals(VerifiedCopy.stage(input, file, stagedSource))) {
                throw new VerifiedCopy.CopyFailure("source_changed", source);
            }
            List<String> metadata = jpeg ? ImageMetadata.jpeg(stagedSource) : ImageMetadata.png(stagedSource);
            BufferedImage original = decode(stagedSource, jpeg);
            best = encode(tool, stagedSource, file, temporary, jpeg, metadata, original, progress);
        } finally {
            Files.deleteIfExists(stagedSource);
        }
        if (!before.equals(VerifiedCopy.sourceHash(input, file))) {
            throw new VerifiedCopy.CopyFailure("source_changed", source);
        }
        try {
            Files.setLastModifiedTime(temporary, file.modified());
        } catch (IOException ignored) {
            // Preserve timestamps when the destination permits it.
        }
        return new Result(best.sha256(), best.bytes());
    }

    private static CandidateFile encode(Path tool, Path source, ArchivePlan.FileTask file, Path temporary,
                                        boolean jpeg, List<String> metadata, BufferedImage original, Consumer<String> progress)
            throws IOException {
        CandidateFile best = null;
        int passes = jpeg ? 2 : 1;
        IOException rejected = null;
        for (int pass = 0; pass < passes; pass++) {
            Path candidate = candidatePath(temporary);
            try {
                progress.accept(jpeg ? "jpeg_encode_lossless" : "png_encode_lossless");
                var args = jpeg ? new ArrayList<>(List.of("-copy", "all", "-optimize")) :
                        new ArrayList<>(List.of("-o", "4", "--nx", "--threads", "1"));
                if (jpeg && pass == 1) {
                    args.add("-progressive");
                }
                // Relative ASCII names also work with Windows builds that use ANSI file APIs.
                args.addAll(List.of(jpeg ? "-outfile" : "--out", candidate.getFileName().toString(), source.getFileName().toString()));
                if (ToolProcess.run(tool, args, candidate.getParent(), Duration.ofMinutes(10)).exitCode() != 0) {
                    throw new VerifiedCopy.CopyFailure("image_tool_failed", file.relativePath());
                }
                long bytes = Files.size(candidate);
                if (bytes >= (best == null ? file.size() : best.bytes())) {
                    throw new VerifiedCopy.CopyFailure("image_no_savings", file.relativePath());
                }
                progress.accept("image_verify_pixels");
                verifyCandidate(candidate, jpeg, metadata, original, source);
                try (var stored = FileChannel.open(candidate, WRITE, NOFOLLOW_LINKS)) {
                    stored.force(true);
                }
                var verified = CandidateFile.inspect(candidate);
                Files.move(candidate, temporary, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                best = verified;
            } catch (InterruptedIOException ex) {
                throw ex;
            } catch (IOException ex) {
                rejected = ex;
            } finally {
                Files.deleteIfExists(candidate);
            }
        }
        if (best == null) {
            throw rejected;
        }
        return best;
    }

    private static void restoreReorderedMetadata(Path source, Path candidate) throws IOException {
        Path reordered = Files.createTempFile(candidate.getParent(), "jpeg-metadata-", ".tmp");
        try {
            Files.delete(reordered);
            JpegMarkers.restore(JpegMarkers.source(source), candidate, reordered);
            Files.move(reordered, candidate, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(reordered);
        }
    }

    boolean available(ArchivePlan.Category category) {
        return switch (category) {
            case JPEG -> binaries.containsKey(JPEGTRAN);
            case PNG -> binaries.containsKey(OXIPNG);
            default -> false;
        };
    }

    static Path candidatePath(Path temporary) {
        return temporary.resolveSibling(temporary.getFileName() + ".image");
    }

    static Path sourcePath(Path temporary, boolean jpeg) {
        return temporary.resolveSibling(temporary.getFileName() + (jpeg ? ".jpg" : ".png"));
    }

    static void verifyCandidate(Path candidate, boolean jpeg, List<String> metadata, BufferedImage original) throws IOException {
        verifyCandidate(candidate, jpeg, metadata, original, null);
    }

    static void verifyCandidate(Path candidate, boolean jpeg, List<String> metadata, BufferedImage original, Path source)
            throws IOException {
        var actual = jpeg ? ImageMetadata.jpeg(candidate) : ImageMetadata.png(candidate);
        if (!metadata.equals(actual) && jpeg && source != null
                && metadata.stream().sorted().toList().equals(actual.stream().sorted().toList())) {
            restoreReorderedMetadata(source, candidate);
            actual = ImageMetadata.jpeg(candidate);
        }
        if (!metadata.equals(actual)) {
            throw new VerifiedCopy.CopyFailure("image_metadata_mismatch", candidate);
        }
        BufferedImage result = decode(candidate, jpeg);
        int width = original.getWidth();
        int height = original.getHeight();
        var sourceRaster = original.getRaster();
        var outputRaster = result.getRaster();
        int bands = sourceRaster.getNumBands();
        if (width != result.getWidth() || height != result.getHeight() || !jpeg
                && (bands != outputRaster.getNumBands()
                    || !Arrays.equals(sourceRaster.getSampleModel().getSampleSize(), outputRaster.getSampleModel().getSampleSize()))) {
            throw new VerifiedCopy.CopyFailure("image_pixels_mismatch", candidate);
        }
        // PNG metadata comparison also covers IHDR, palette and tRNS. Equal samples then imply equal RGBA.
        int[] sourceRow = new int[Math.multiplyExact(width, jpeg ? 1 : bands)];
        int[] resultRow = new int[sourceRow.length];
        for (int y = 0; y < height; y++) {
            if (Thread.currentThread().isInterrupted()) {
                throw new InterruptedIOException("Image verification interrupted");
            }
            if (jpeg) {
                original.getRGB(0, y, width, 1, sourceRow, 0, width);
                result.getRGB(0, y, width, 1, resultRow, 0, width);
            } else {
                sourceRaster.getPixels(0, y, width, 1, sourceRow);
                outputRaster.getPixels(0, y, width, 1, resultRow);
            }
            if (!Arrays.equals(sourceRow, resultRow)) {
                throw new VerifiedCopy.CopyFailure("image_pixels_mismatch", candidate);
            }
        }
    }

    static long pixelCount(Path path, boolean jpeg) throws IOException {
        var reader = reader(path, jpeg);
        try (var input = new FileImageInputStream(path.toFile())) {
            reader.setInput(input, true, true);
            return checkedPixelCount(path, reader);
        } catch (IllegalArgumentException | IndexOutOfBoundsException ex) {
            throw new IOException("Повреждённое изображение.", ex);
        } finally {
            reader.dispose();
        }
    }

    private static ImageReader reader(Path path, boolean jpeg) throws IOException {
        var readers = ImageIO.getImageReadersByFormatName(jpeg ? "JPEG" : "PNG");
        if (!readers.hasNext()) {
            throw new VerifiedCopy.CopyFailure("image_decoder_unavailable", path);
        }
        return readers.next();
    }

    private static long checkedPixelCount(Path path, ImageReader reader) throws IOException {
        int width = reader.getWidth(0);
        int height = reader.getHeight(0);
        long pixels = (long) width * height;
        long maximumPixels = Math.min(40_000_000, Runtime.getRuntime().maxMemory() / 64);
        if (width <= 0 || height <= 0 || pixels > maximumPixels || width > 100_000) {
            throw new VerifiedCopy.CopyFailure("image_decoding_limit", path);
        }
        return pixels;
    }

    static BufferedImage decode(Path path, boolean jpeg) throws IOException {
        var reader = reader(path, jpeg);
        try (var input = new FileImageInputStream(path.toFile())) {
            reader.setInput(input, true, true);
            var warnings = new ArrayList<String>();
            reader.addIIOReadWarningListener((source, warning) -> warnings.add(warning));
            checkedPixelCount(path, reader);
            var result = reader.read(0);
            if (!warnings.isEmpty()) {
                throw new VerifiedCopy.CopyFailure("image_decoder_warning", path);
            }
            return result;
        } catch (IllegalArgumentException | IndexOutOfBoundsException ex) {
            throw new IOException("Повреждённое изображение.", ex);
        } finally {
            reader.dispose();
        }
    }
}
