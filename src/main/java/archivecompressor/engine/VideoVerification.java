package archivecompressor.engine;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;

final class VideoVerification {
    private static final Duration TIMEOUT = Duration.ofHours(2);
    private static final List<String> VIDEO_PARAMETERS = List.of("width", "height", "sample_aspect_ratio", "display_aspect_ratio",
            "color_range", "color_space", "color_transfer", "color_primaries", "chroma_location", "field_order");
    private static final List<String> AUDIO_PARAMETERS = List.of("codec_name", "sample_rate", "channels", "channel_layout");
    private static final List<String> TIMING = List.of("time_base", "start_pts", "duration_ts");
    private static final Set<String> GENERATED_TAGS = Set.of("format.tags.major_brand", "format.tags.minor_version",
            "format.tags.compatible_brands", "format.tags.encoder");
    private static final Pattern PCM_HASH = Pattern.compile("SHA256=[0-9a-f]{64}");
    private static final String VMAF_NORMALIZATION = "scale=in_range=auto:out_range=limited,format=yuv420p,"
            + "setparams=range=limited,settb=AVTB,setpts=PTS-STARTPTS";

    record Measured(int frames, long sourceBytes, long resultBytes, VideoQualityGate.Scores scores) {
        boolean accepted() {
            return VideoQualityGate.passes(sourceBytes, resultBytes, scores);
        }
    }

    private VideoVerification() {}

    static Measured verify(Path ffmpeg, Path ffprobe, Path input, Path candidate, Path work) throws IOException {
        var sourceFields = VideoProbe.readReport(ffprobe, input, work);
        var candidateFields = VideoProbe.readReport(ffprobe, candidate, work);
        var source = VideoProbe.classify(sourceFields, false).orElseThrow(() -> failure("video_unsupported_source", input));
        var encoded = VideoProbe.classify(candidateFields, true).orElseThrow(() -> failure("video_unsupported_result", candidate));
        if (!source.equals(encoded) || !matchesMetadata(sourceFields, candidateFields, source)) {
            throw failure("video_streams_changed", candidate);
        }
        var sourceTimeline = VideoTimeline.inspect(ffprobe, input, work, source);
        var encodedTimeline = VideoTimeline.inspect(ffprobe, candidate, work, encoded);
        if (sourceTimeline.isEmpty() || !sourceTimeline.equals(encodedTimeline)) {
            throw failure("video_timeline_changed", candidate);
        }
        for (int stream : source.audioTracks()) {
            if (!pcm(ffmpeg, input, work, stream).equals(pcm(ffmpeg, candidate, work, stream))) {
                throw failure("video_pcm_changed", candidate);
            }
        }
        int frames = sourceTimeline.orElseThrow().frames();
        return new Measured(frames, Files.size(input), Files.size(candidate), vmaf(ffmpeg, input, candidate, work, frames));
    }

    static boolean matchesMetadata(Map<String, String> source, Map<String, String> candidate, VideoProbe.Candidate streams) {
        if (!same(source, candidate, "format.", List.of("start_time", "duration"))) {
            return false;
        }
        String video = "streams.stream." + streams.videoTrack() + ".";
        if (!same(source, candidate, video, VIDEO_PARAMETERS) || !same(source, candidate, video, TIMING)
                || !"hvc1".equals(candidate.get(video + "codec_tag_string"))) {
            return false;
        }
        for (int track : streams.audioTracks()) {
            String audio = "streams.stream." + track + ".";
            if (!same(source, candidate, audio, AUDIO_PARAMETERS) || !same(source, candidate, audio, TIMING)) {
                return false;
            }
        }
        var sourceMetadata = source.entrySet().stream().filter(entry -> persistent(entry.getKey())).toList();
        var encodedMetadata = candidate.entrySet().stream().filter(entry -> persistent(entry.getKey())).toList();
        return sourceMetadata.size() == encodedMetadata.size() && sourceMetadata.stream().allMatch(entry -> candidate.containsKey(entry.getKey())
                && entry.getValue().equals(candidate.get(entry.getKey())));
    }

    private static boolean persistent(String key) {
        return key.contains(".disposition.") || key.startsWith("chapters.")
                || key.contains(".tags.") && !key.endsWith(".tags.encoder") && !GENERATED_TAGS.contains(key);
    }

    private static boolean same(Map<String, String> source, Map<String, String> candidate, String prefix, List<String> fields) {
        return fields.stream().map(field -> prefix + field).allMatch(key -> Objects.equals(source.get(key), candidate.get(key)));
    }

    private static String pcm(Path ffmpeg, Path input, Path work, int stream) throws IOException {
        var output = ToolProcess.run(ffmpeg, List.of("-v", "error", "-nostdin", "-xerror", "-threads", "2",
                "-i", input.toString(), "-map", "0:" + stream, "-c:a", "pcm_s32le", "-f", "hash", "-hash", "sha256", "-"),
                work, TIMEOUT);
        String checksum = output.stdout().text().strip();
        if (output.exitCode() != 0 || !output.stderr().text().isBlank() || !PCM_HASH.matcher(checksum).matches()) {
            throw failure("video_pcm_verification_failed", input);
        }
        return checksum;
    }

    private static VideoQualityGate.Scores vmaf(Path ffmpeg, Path input, Path candidate, Path work, int frames) throws IOException {
        Path scratch = Files.createTempDirectory(work, "vmaf-");
        Path log = scratch.resolve("frames.csv");
        try {
            String graph = "[0:v]" + VMAF_NORMALIZATION + "[candidate];[1:v]" + VMAF_NORMALIZATION + "[reference];"
                    + "[candidate][reference]libvmaf=model=version=" + VideoQualityGate.VMAF_MODEL
                    + ":log_fmt=csv:log_path=frames.csv:n_threads=4:n_subsample=1:shortest=1:repeatlast=0";
            var result = ToolProcess.run(ffmpeg, List.of("-v", "error", "-nostdin", "-xerror", "-threads", "4", "-i", candidate.toString(),
                    "-threads", "4", "-i", input.toString(), "-filter_complex_threads", "4", "-filter_complex", graph, "-an", "-f", "null", "-"),
                    scratch, TIMEOUT);
            if (result.exitCode() != 0 || !result.stderr().text().isBlank()) {
                throw failure("video_vmaf_execution_failed", candidate);
            }
            return VideoQualityGate.read(log, frames);
        } finally {
            Files.deleteIfExists(log);
            Files.delete(scratch);
        }
    }

    private static IOException failure(String reason, Path input) {
        return new VerifiedCopy.CopyFailure(reason, input);
    }
}
