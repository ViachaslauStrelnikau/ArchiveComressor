package archivecompressor.engine;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;

import static java.nio.file.LinkOption.NOFOLLOW_LINKS;
import static java.nio.file.StandardCopyOption.ATOMIC_MOVE;
import static java.nio.file.StandardOpenOption.WRITE;

final class Jpeg2000Conversion {
    private static final Duration TIMEOUT = Duration.ofMinutes(10);
    private static final byte[] JFIF = {'J','F','I','F',0,1,2,0,0,1,0,1,0,0};
    record Result(CandidateFile candidate, String reason) {}
    private Jpeg2000Conversion() {}

    static Result prepare(Path tools, Path input, ArchivePlan.FileTask file, Path temporary,
                          int quality, boolean progressive, Jpeg2000Info.Image expected) throws IOException {
        Path ffmpeg = tools.resolve(NativeTools.Tool.FFMPEG.executable);
        Path encoder = tools.resolve(NativeTools.Tool.CJPEGLI.executable);
        Path metric = tools.resolve(NativeTools.Tool.SSIMULACRA2.executable);
        if (!Files.isRegularFile(ffmpeg, NOFOLLOW_LINKS) || !Files.isRegularFile(encoder, NOFOLLOW_LINKS)
                || !Files.isRegularFile(metric, NOFOLLOW_LINKS) || !JpegCalibration.matches(encoder, true)
                || !JpegCalibration.matches(metric, false)) throw failure("jp2_tool_unavailable", file.relativePath());
        Path work = Files.createTempDirectory(temporary.getParent(), "jp2-input-");
        Path source = work.resolve("input.jp2"), original = work.resolve("original.ppm"),
                encoded = work.resolve("encoded.jpg"), candidate = work.resolve("candidate.jpg"),
                result = work.resolve("result.ppm");
        try {
            String sourceHash = VerifiedCopy.stage(input, file, source);
            var image = Jpeg2000Info.inspect(source);
            if (!image.equals(expected)) throw failure("source_changed", source);
            long required = Math.addExact(Math.multiplyExact(image.pixels(), 9), Math.multiplyExact(file.size(), 2));
            if (Files.getFileStore(work).getUsableSpace() < required) throw failure("jp2_insufficient_space", source);
            run(ffmpeg, List.of("-v", "error", "-xerror", "-nostdin", "-threads", "1", "-noautorotate", "-i", "input.jp2",
                    "-frames:v", "1", "-pix_fmt", "rgb24", "-vcodec", "ppm", "-f", "image2", "original.ppm"), work);
            run(encoder, List.of("original.ppm", "encoded.jpg", "-q", Integer.toString(quality), "-p", progressive ? "2" : "0"), work);
            var metadata = new java.util.ArrayList<JpegMarkers.Segment>();
            metadata.add(new JpegMarkers.Segment(0xe0, JFIF));
            for (String comment : image.comments())
                metadata.add(new JpegMarkers.Segment(0xfe, java.util.HexFormat.of().parseHex(comment)));
            JpegMarkers.restore(new JpegMarkers.Header(metadata, 1, true), encoded, candidate);
            ImageMetadata.jpeg(candidate);
            var decoded = LosslessImage.decode(candidate, true);
            if (decoded.getWidth() != image.width() || decoded.getHeight() != image.height()) throw failure("jp2_dimensions_changed", source);
            if (Files.size(candidate) >= file.size()) return new Result(null, "jp2_no_savings");
            run(ffmpeg, List.of("-v", "error", "-xerror", "-nostdin", "-threads", "1", "-noautorotate", "-i", "candidate.jpg",
                    "-frames:v", "1", "-pix_fmt", "rgb24", "-vcodec", "ppm", "-f", "image2", "result.ppm"), work);
            var measured = ToolProcess.run(metric, List.of("original.ppm", "result.ppm"), work, TIMEOUT);
            if (measured.exitCode() != 0 || measured.stdout().truncated()) throw failure("jp2_quality_metric_failed", source);
            if (!JpegCalibration.validScore(JpegCalibration.parseScore(measured.stdout().text())))
                return new Result(null, "jp2_quality_rejected");
            if (!sourceHash.equals(VerifiedCopy.sourceHash(input, file))) throw failure("source_changed", source);
            Files.setLastModifiedTime(candidate, file.modified());
            try (var stored = FileChannel.open(candidate, WRITE, NOFOLLOW_LINKS)) { stored.force(true); }
            CandidateFile checked = CandidateFile.inspect(candidate);
            Files.move(candidate, temporary, ATOMIC_MOVE);
            return new Result(checked, image.discardedUnknownMetadata()
                    ? "jp2_jpegli_metadata_discarded" : "jp2_jpegli_encoded");
        } finally {
            Files.deleteIfExists(result);
            Files.deleteIfExists(candidate);
            Files.deleteIfExists(encoded);
            Files.deleteIfExists(original);
            Files.deleteIfExists(source);
            Files.deleteIfExists(work);
        }
    }

    private static void run(Path executable, List<String> arguments, Path work) throws IOException {
        if (ToolProcess.run(executable, arguments, work, TIMEOUT).exitCode() != 0) throw failure("jp2_processing_failed", work);
    }

    private static IOException failure(String code, Path path) {
        return new VerifiedCopy.CopyFailure(code, path);
    }
}
