package archivecompressor.engine;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.channels.FileChannel;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

final class VideoCalibration {
    private static final Duration TIMEOUT = Duration.ofHours(2);
    private static final List<String> FFMPEG = List.of("-v", "error", "-nostdin", "-xerror");
    private static final Map<String, String> COLOR_OPTIONS = Map.of("color_range", "-color_range",
            "color_space", "-colorspace", "color_transfer", "-color_trc", "color_primaries", "-color_primaries");

    private static final int CRF = 16;
    record Measured(int crf, VideoVerification.Measured verification) {}

    private VideoCalibration() {}

    static Optional<Measured> measure(Path ffmpeg, Path ffprobe, Path input, Path work, CompressionSettings.VideoQuality profile)
            throws IOException {
        return measure(ffmpeg, ffprobe, input, work, profile, null, Parallelism.videoThreads(Runtime.getRuntime().availableProcessors()), false, VideoQualityGate.MIN_VMAF, ignored -> {});
    }

    static Optional<CandidateFile> prepare(Path tools, Path input, ArchivePlan.FileTask file, Path temporary,
                                           CompressionSettings.VideoQuality profile, int cpu, boolean legacy, double minimum,
                                           java.util.function.Consumer<String> progress) throws IOException {
        Path source = VerifiedCopy.destination(input, file.relativePath(), false);
        String hash = VerifiedCopy.sourceHash(input, file);
        var result = measure(tools.resolve(NativeTools.Tool.FFMPEG.executable),
                tools.resolve(NativeTools.Tool.FFPROBE.executable), source, temporary.getParent(), profile, temporary, cpu, legacy, minimum, progress);
        if (result.isEmpty()) {
            return Optional.empty();
        }
        if (!hash.equals(VerifiedCopy.sourceHash(input, file))) {
            throw new VerifiedCopy.CopyFailure("source_changed", source);
        }
        Files.setLastModifiedTime(temporary, file.modified());
        try (var stored = FileChannel.open(temporary, java.nio.file.StandardOpenOption.WRITE, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
            stored.force(true);
        }
        var verified = CandidateFile.inspect(temporary);
        if (verified.bytes() != result.orElseThrow().verification().resultBytes()) {
            throw new VerifiedCopy.CopyFailure("candidate_changed", temporary);
        }
        return Optional.of(verified);
    }

    private static Optional<Measured> measure(Path ffmpeg, Path ffprobe, Path input, Path work,
                                               CompressionSettings.VideoQuality profile, Path prepared, int cpu, boolean legacy, double minimum,
                                               java.util.function.Consumer<String> progress) throws IOException {
        if (profile == CompressionSettings.VideoQuality.ORIGINAL || !VideoProbe.supportedName(input)) {
            return Optional.empty();
        }
        String sourceHash = VerifiedCopy.hash(input);
        progress.accept("video_probe");
        var fields = VideoProbe.readReport(ffprobe, input, work);
        var proposed = VideoProbe.classify(fields, false);
        if (proposed.isEmpty()) {
            if (prepared != null) {
                throw new VerifiedCopy.CopyFailure("video_unsupported_source", input);
            }
            return Optional.empty();
        }
        var stream = proposed.orElseThrow();
        var timeline = VideoTimeline.inspect(ffprobe, input, work, stream, cpu);
        if (timeline.isEmpty()) {
            throw new VerifiedCopy.CopyFailure("video_unsupported_timeline", input);
        }
        if (Files.getFileStore(work).getUsableSpace() / 2 < Files.size(input)) {
            throw new VerifiedCopy.CopyFailure("video_insufficient_temporary_space", input);
        }
        try (var scratch = new Scratch(work)) {
            var result = full(ffmpeg, ffprobe, input, scratch.path, CRF, fields, stream, cpu, legacy, progress);
            if (result.accepted(minimum)) {
                requireSameSource(input, sourceHash);
                retainCandidate(scratch.path, prepared);
                return Optional.of(new Measured(CRF, result));
            }
            return Optional.empty();
        }
    }

    private static void retainCandidate(Path work, Path prepared) throws IOException {
        if (prepared != null) {
            Files.move(work.resolve("full.mp4"), prepared);
        }
    }

    private static void requireSameSource(Path input, String expected) throws IOException {
        if (!expected.equals(VerifiedCopy.hash(input))) {
            throw new VerifiedCopy.CopyFailure("source_changed", input);
        }
    }

    private static VideoVerification.Measured full(Path ffmpeg, Path ffprobe, Path input, Path work, int crf,
                                                    Map<String, String> fields, VideoProbe.Candidate stream, int cpu, boolean legacy,
                                                    java.util.function.Consumer<String> progress) throws IOException {
        Path candidate = work.resolve("full.mp4");
        Files.deleteIfExists(candidate);
        progress.accept("video_full_" + crf);
        encode(ffmpeg, input, candidate, work, crf, fields, stream, cpu, legacy);
        if (!VideoQualityGate.savesEnough(Files.size(input), Files.size(candidate))) {
            throw new VerifiedCopy.CopyFailure("video_no_savings", input);
        }
        boolean unspecifiedSignal = hasUnspecifiedColorSignal(fields, stream.videoTrack());
        if (unspecifiedSignal) {
            HevcRangeSignal.preserveUnspecified(ffmpeg, candidate, work);
        } else if (hasUnspecifiedRange(fields, stream.videoTrack())
                && "h264".equals(fields.get("streams.stream." + stream.videoTrack() + ".codec_name"))
                && hasBt709(fields, stream.videoTrack()) && HevcRangeSignal.hasUnspecifiedBt709(input)) {
            HevcRangeSignal.preserveUnspecifiedBt709(ffmpeg, candidate, work);
            unspecifiedSignal = true;
        }
        progress.accept("video_verify");
        return VideoVerification.verify(ffmpeg, ffprobe, input, candidate, work, cpu, unspecifiedSignal);
    }

    static boolean hasUnspecifiedColorSignal(Map<String, String> fields, int track) {
        String prefix = "streams.stream." + track + ".";
        return COLOR_OPTIONS.keySet().stream().allMatch(key ->
                List.of("unknown", "unspecified").contains(fields.getOrDefault(prefix + key, "unknown")));
    }

    static boolean hasUnspecifiedRange(Map<String, String> fields, int track) {
        return List.of("unknown", "unspecified").contains(fields.getOrDefault("streams.stream." + track + ".color_range", "unknown"));
    }

    private static boolean hasBt709(Map<String, String> fields, int track) {
        String prefix = "streams.stream." + track + ".";
        return List.of("color_space", "color_transfer", "color_primaries").stream()
                .allMatch(key -> "bt709".equals(fields.get(prefix + key)));
    }

    private static void encode(Path ffmpeg, Path input, Path output, Path work, int crf, Map<String, String> fields,
                               VideoProbe.Candidate stream, int cpu, boolean legacy) throws IOException {
        int decodeThreads = Math.max(1, cpu / 4);
        int frameThreads = Math.min(4, Math.max(1, cpu / 4));
        int pool = Math.max(1, cpu - decodeThreads - frameThreads);
        var args = new ArrayList<>(List.of("-threads", Integer.toString(decodeThreads), "-i", input.toString()));
        for (int track : stream.mediaTracks()) {
            args.addAll(List.of("-map", "0:" + track));
        }
        args.addAll(List.of("-map_metadata", "0", "-c", "copy", "-write_tmcd", "0"));
        if (!Integer.toString(stream.mediaTracks().size()).equals(fields.get("format.nb_streams"))) {
            args.addAll(List.of("-movflags", "use_metadata_tags"));
        }
        args.addAll(List.of("-c:v", "libx265", "-preset", legacy ? "slow" : "medium", "-crf", Integer.toString(crf), "-filter_threads", Integer.toString(decodeThreads),
                "-x265-params", "pools=" + pool + ":frame-threads=" + frameThreads + ":log-level=error", "-fps_mode", "passthrough", "-tag:v", "hvc1"));
        String prefix = "streams.stream." + stream.videoTrack() + ".";
        for (var field : COLOR_OPTIONS.entrySet()) {
            String value = fields.getOrDefault(prefix + field.getKey(), "unknown");
            if (!List.of("unknown", "unspecified", "reserved").contains(value)) {
                args.addAll(List.of(field.getValue(), value));
            }
        }
        if ("pc".equals(fields.get(prefix + "color_range"))) {
            args.addAll(List.of("-vf", "scale=in_range=full:out_range=full", "-pix_fmt", "yuv420p"));
        }
        if (stream.timeBase().numerator() == 1) {
            args.addAll(List.of("-video_track_timescale", Integer.toString(stream.timeBase().denominator())));
        }
        args.add(output.toString());
        run(ffmpeg, work, args);
    }

    private static void run(Path ffmpeg, Path work, List<String> args) throws IOException {
        var command = new ArrayList<>(FFMPEG);
        command.addAll(args);
        var result = ToolProcess.run(ffmpeg, command, work, TIMEOUT);
        if (result.exitCode() != 0 || !result.stderr().text().isBlank()) {
            throw new IOException("FFmpeg не завершил калибровочное кодирование. Код " + result.exitCode()
                    + ". " + result.stderr().text().strip());
        }
    }

    private static final class Scratch implements AutoCloseable {
        private final Path path;

        private Scratch(Path work) throws IOException {
            path = Files.createTempDirectory(work, "hevc-calibration-");
        }

        @Override
        public void close() throws IOException {
            for (String file : List.of("full.mp4")) {
                Files.deleteIfExists(path.resolve(file));
            }
            Files.delete(path);
        }
    }
}
