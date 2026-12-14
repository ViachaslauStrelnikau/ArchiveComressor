package archivecompressor.engine;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.channels.FileChannel;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;

final class VideoCalibration {
    private static final Duration TIMEOUT = Duration.ofHours(2);
    private static final List<String> FFMPEG = List.of("-v", "error", "-nostdin", "-xerror", "-threads", "4");
    private static final Map<String, String> COLOR_OPTIONS = Map.of("color_range", "-color_range",
            "color_space", "-colorspace", "color_transfer", "-color_trc", "color_primaries", "-color_primaries");

    record Sample(int start, int end) {}
    record Measured(int crf, VideoVerification.Measured verification) {}

    private VideoCalibration() {}

    static Optional<Measured> measure(Path ffmpeg, Path ffprobe, Path input, Path work, CompressionSettings.VideoQuality profile)
            throws IOException {
        return measure(ffmpeg, ffprobe, input, work, profile, null, ignored -> {});
    }

    static Optional<CandidateFile> prepare(Path tools, Path input, ArchivePlan.FileTask file, Path temporary,
                                           CompressionSettings.VideoQuality profile, java.util.function.Consumer<String> progress) throws IOException {
        Path source = VerifiedCopy.destination(input, file.relativePath(), false);
        String hash = VerifiedCopy.sourceHash(input, file);
        var result = measure(tools.resolve(NativeTools.Tool.FFMPEG.executable),
                tools.resolve(NativeTools.Tool.FFPROBE.executable), source, temporary.getParent(), profile, temporary, progress);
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
                                               CompressionSettings.VideoQuality profile, Path prepared,
                                               java.util.function.Consumer<String> progress) throws IOException {
        var choices = VideoQualityGate.crfs(profile);
        if (choices.isEmpty() || !VideoProbe.supportedName(input)) {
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
        var timeline = VideoTimeline.inspect(ffprobe, input, work, stream);
        if (timeline.isEmpty()) {
            throw new VerifiedCopy.CopyFailure("video_unsupported_timeline", input);
        }
        var samples = samples(timeline.orElseThrow().frames(), stream.rate());
        int longest = samples.stream().mapToInt(sample -> sample.end() - sample.start()).max().orElseThrow();
        long available = Files.getFileStore(work).getUsableSpace();
        long pixels = (long) stream.width() * stream.height();
        if (available / 4 / longest < pixels || available / 2 < Files.size(input)) {
            throw new VerifiedCopy.CopyFailure("video_insufficient_temporary_space", input);
        }
        try (var scratch = new Scratch(work)) {
            var sampleBytes = new TreeMap<Integer, Long>();
            choices.forEach(crf -> sampleBytes.put(crf, 0L));
            for (int i = 0; i < samples.size(); i++) {
                var sample = samples.get(i);
                progress.accept("video_sample_" + (i + 1) + "/" + samples.size());
                Path reference = scratch.path.resolve("reference.mkv");
                Path candidate = scratch.path.resolve("sample.mp4");
                boolean fullRange = "pc".equals(fields.get("streams.stream." + stream.videoTrack() + ".color_range"));
                makeSample(ffmpeg, input, stream, sample, reference, scratch.path, fullRange);
                for (int crf : List.copyOf(sampleBytes.keySet())) {
                    encode(ffmpeg, reference, candidate, scratch.path, crf, fields, stream, true);
                    var score = VideoVerification.vmaf(ffmpeg, reference, candidate, scratch.path, sample.end() - sample.start());
                    if (VideoQualityGate.passesVmaf(score)) {
                        sampleBytes.merge(crf, Files.size(candidate), Math::addExact);
                    } else {
                        sampleBytes.remove(crf);
                    }
                    Files.delete(candidate);
                }
                Files.delete(reference);
                if (sampleBytes.isEmpty()) {
                    return Optional.empty();
                }
            }
            int crf = sampleBytes.entrySet().stream().min(Comparator.comparingLong(Map.Entry::getValue)).orElseThrow().getKey();
            var first = full(ffmpeg, ffprobe, input, scratch.path, crf, fields, stream, progress);
            if (first.accepted()) {
                requireSameSource(input, sourceHash);
                retainCandidate(scratch.path, prepared);
                return Optional.of(new Measured(crf, first));
            }
            var retry = sampleBytes.lowerKey(crf);
            if (retry != null && !VideoQualityGate.passesVmaf(first.scores())) {
                var second = full(ffmpeg, ffprobe, input, scratch.path, retry, fields, stream, progress);
                if (second.accepted()) {
                    requireSameSource(input, sourceHash);
                    retainCandidate(scratch.path, prepared);
                    return Optional.of(new Measured(retry, second));
                }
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

    static List<Sample> samples(int frames, VideoProbe.Rate rate) {
        int length = (int) Math.min(Math.max(1L, Math.ceilDiv((long) rate.numerator(), rate.denominator())), frames);
        if (frames < 3L * length) {
            return List.of(new Sample(0, frames));
        }
        int center = (frames - length) / 2;
        return List.of(new Sample(0, length), new Sample(center, center + length), new Sample(frames - length, frames));
    }

    private static void makeSample(Path ffmpeg, Path input, VideoProbe.Candidate stream, Sample sample, Path reference,
                                   Path work, boolean fullRange) throws IOException {
        String selection = "trim=start_frame=" + sample.start() + ":end_frame=" + sample.end() + ",setpts=PTS-STARTPTS";
        if (fullRange) {
            selection += ",scale=in_range=full:out_range=full,format=yuv420p";
        }
        var args = new ArrayList<>(List.of("-i", input.toString(), "-map", "0:" + stream.videoTrack(), "-an", "-vf", selection,
                "-frames:v", Integer.toString(sample.end() - sample.start()), "-c:v", "ffv1", "-threads:v", "2",
                "-fps_mode", "passthrough"));
        if (fullRange) {
            args.addAll(List.of("-color_range", "pc"));
        }
        args.add(reference.toString());
        run(ffmpeg, work, args);
    }

    private static VideoVerification.Measured full(Path ffmpeg, Path ffprobe, Path input, Path work, int crf,
                                                    Map<String, String> fields, VideoProbe.Candidate stream,
                                                    java.util.function.Consumer<String> progress) throws IOException {
        Path candidate = work.resolve("full.mp4");
        Files.deleteIfExists(candidate);
        progress.accept("video_full_" + crf);
        encode(ffmpeg, input, candidate, work, crf, fields, stream, false);
        progress.accept("video_verify");
        return VideoVerification.verify(ffmpeg, ffprobe, input, candidate, work);
    }

    private static void encode(Path ffmpeg, Path input, Path output, Path work, int crf, Map<String, String> fields,
                               VideoProbe.Candidate stream, boolean sample) throws IOException {
        var args = new ArrayList<>(List.of("-i", input.toString()));
        if (sample) {
            args.addAll(List.of("-map", "0:v:0", "-an"));
        } else {
            for (int track : stream.mediaTracks()) {
                args.addAll(List.of("-map", "0:" + track));
            }
            args.addAll(List.of("-map_metadata", "0", "-c", "copy", "-write_tmcd", "0"));
            if (!Integer.toString(stream.mediaTracks().size()).equals(fields.get("format.nb_streams"))) {
                args.addAll(List.of("-movflags", "use_metadata_tags"));
            }
        }
        args.addAll(List.of("-c:v", "libx265", "-preset", "slow", "-crf", Integer.toString(crf), "-threads:v", "4",
                "-x265-params", "pools=4:frame-threads=2:log-level=error", "-fps_mode", "passthrough", "-tag:v", "hvc1"));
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
        if (!sample && stream.timeBase().numerator() == 1) {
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
            for (String file : List.of("reference.mkv", "sample.mp4", "full.mp4")) {
                Files.deleteIfExists(path.resolve(file));
            }
            Files.delete(path);
        }
    }
}
