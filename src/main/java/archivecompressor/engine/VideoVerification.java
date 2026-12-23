package archivecompressor.engine;

import java.io.IOException;
import java.math.BigDecimal;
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
    private static final Pattern LOCATION = Pattern.compile("([+-]\\d+\\.\\d+)([+-]\\d+\\.\\d+)([+-]\\d+(?:\\.\\d+)?)?/?");
    private static final Set<String> DEFAULT_HANDLERS = Set.of("VideoHandler", "SoundHandler", "SubtitleHandler");
    // The full verification checks frame timestamps separately. Pair frames by index so
    // different container time bases in the calibration samples cannot skip a frame.
    private static final String VMAF_NORMALIZATION = "scale=in_range=auto:out_range=limited,format=yuv420p,"
            + "setparams=range=limited,settb=1/60,setpts=N";

    record Measured(int frames, long sourceBytes, long resultBytes, VideoQualityGate.Scores scores) {
        boolean accepted() {
            return VideoQualityGate.passes(sourceBytes, resultBytes, scores);
        }

        boolean accepted(double minimum) {
            return VideoQualityGate.passes(sourceBytes, resultBytes, scores, minimum);
        }
    }

    private VideoVerification() {}

    static Measured verify(Path ffmpeg, Path ffprobe, Path input, Path candidate, Path work, int cpu,
                           boolean verifiedUnspecifiedSignal) throws IOException {
        var sourceFields = VideoProbe.readReport(ffprobe, input, work);
        var source = VideoProbe.classify(sourceFields, false).orElseThrow(() -> failure("video_unsupported_source", input));
        var candidateFields = VideoProbe.readReport(ffprobe, candidate, work);
        var encoded = checkStructure(candidate, sourceFields, source, candidateFields, verifiedUnspecifiedSignal);
        var sourceTimeline = VideoTimeline.inspect(ffprobe, input, work, source, cpu);
        var encodedTimeline = VideoTimeline.inspect(ffprobe, candidate, work, encoded, cpu);
        if (sourceTimeline.isEmpty() || !sourceTimeline.equals(encodedTimeline)) {
            throw failure("video_timeline_changed", candidate);
        }
        for (int i = 0; i < source.audioTracks().size(); i++) {
            if (!pcm(ffmpeg, input, work, source.audioTracks().get(i))
                    .equals(pcm(ffmpeg, candidate, work, encoded.audioTracks().get(i)))) {
                throw failure("video_pcm_changed", candidate);
            }
        }
        for (int i = 0; i < source.subtitleTracks().size(); i++) {
            verifySubtitle(ffprobe, input, source.subtitleTracks().get(i), candidate, encoded.subtitleTracks().get(i), work);
        }
        int frames = sourceTimeline.orElseThrow().frames();
        return new Measured(frames, Files.size(input), Files.size(candidate), vmaf(ffmpeg, input, candidate, work, frames, cpu));
    }

    static void verifyStructure(Path ffprobe, Path candidate, Path work, Map<String, String> sourceFields,
                                VideoProbe.Candidate source, boolean verifiedUnspecifiedSignal) throws IOException {
        var candidateFields = VideoProbe.readReport(ffprobe, candidate, work);
        var encoded = checkStructure(candidate, sourceFields, source, candidateFields, verifiedUnspecifiedSignal);
        if (!matchesFastTiming(sourceFields, source.videoTrack(), candidateFields, encoded.videoTrack())) {
            throw failure("video_timeline_changed", candidate);
        }
    }

    private static VideoProbe.Candidate checkStructure(Path candidate, Map<String, String> sourceFields,
                                                      VideoProbe.Candidate source, Map<String, String> candidateFields,
                                                      boolean verifiedUnspecifiedSignal) throws IOException {
        var encoded = VideoProbe.classify(candidateFields, true).orElseThrow(() -> failure("video_unsupported_result", candidate));
        if (!matchesLayout(source, encoded)
                || !matchesMetadata(remap(sourceFields, source), candidateFields, encoded, source.hasTimecode(),
                        verifiedUnspecifiedSignal)) {
            throw failure("video_streams_changed", candidate);
        }
        return encoded;
    }

    static boolean matchesFastTiming(Map<String, String> source, int sourceTrack, Map<String, String> candidate,
                                     int candidateTrack) {
        try {
            var duration = new BigDecimal(source.getOrDefault("format.duration", ""));
            long frames = Long.parseLong(source.getOrDefault("streams.stream." + sourceTrack + ".nb_frames", ""));
            return duration.signum() > 0 && duration.compareTo(new BigDecimal(candidate.getOrDefault("format.duration", ""))) == 0
                    && frames > 0 && frames == Long.parseLong(candidate.getOrDefault("streams.stream." + candidateTrack + ".nb_frames", ""));
        } catch (NumberFormatException ex) {
            return false;
        }
    }

    private static boolean matchesLayout(VideoProbe.Candidate source, VideoProbe.Candidate candidate) {
        var tracks = source.mediaTracks();
        return tracks.indexOf(source.videoTrack()) == candidate.videoTrack()
                && source.audioTracks().stream().map(tracks::indexOf).toList().equals(candidate.audioTracks())
                && source.subtitleTracks().stream().map(tracks::indexOf).toList().equals(candidate.subtitleTracks())
                && source.rate().equals(candidate.rate()) && source.timeBase().equals(candidate.timeBase());
    }

    static Map<String, String> remap(Map<String, String> fields, VideoProbe.Candidate source) {
        var tracks = source.mediaTracks();
        var remapped = new java.util.HashMap<String, String>();
        String prefix = "streams.stream.";
        fields.forEach((key, value) -> {
            if (!key.startsWith(prefix)) {
                remapped.put(key, value);
            }
        });
        for (int position = 0; position < tracks.size(); position++) {
            String original = prefix + tracks.get(position) + ".";
            String output = prefix + position + ".";
            fields.forEach((key, value) -> {
                if (key.startsWith(original)) {
                    remapped.put(output + key.substring(original.length()), value);
                }
            });
        }
        return remapped;
    }

    static boolean matchesMetadata(Map<String, String> source, Map<String, String> candidate, VideoProbe.Candidate streams,
                                   boolean ignoreTimecode) {
        return matchesMetadata(source, candidate, streams, ignoreTimecode, false);
    }

    static boolean matchesMetadata(Map<String, String> source, Map<String, String> candidate, VideoProbe.Candidate streams,
                                   boolean ignoreTimecode, boolean verifiedUnspecifiedSignal) {
        if (!same(source, candidate, "format.", List.of("start_time", "duration"))) {
            return false;
        }
        String video = "streams.stream." + streams.videoTrack() + ".";
        String range = video + "color_range";
        if (verifiedUnspecifiedSignal && VideoCalibration.hasUnspecifiedRange(source, streams.videoTrack())
                && "tv".equals(candidate.get(range))) {
            // FFmpeg's HEVC decoder reports limited range even when the SPS carries no signal type.
            candidate = new java.util.HashMap<>(candidate);
            if (source.containsKey(range)) {
                candidate.put(range, source.get(range));
            } else {
                candidate.remove(range);
            }
        }
        return matchesStreamMetadata(source, candidate, streams, ignoreTimecode, video);
    }

    private static boolean matchesStreamMetadata(Map<String, String> source, Map<String, String> candidate,
                                                 VideoProbe.Candidate streams, boolean ignoreTimecode, String video) {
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
        for (int track : streams.subtitleTracks()) {
            String subtitle = "streams.stream." + track + ".";
            if (!same(source, candidate, subtitle, TIMING) || !same(source, candidate, subtitle, List.of("codec_name"))) {
                return false;
            }
        }
        boolean quickTime = "qt".equals(source.getOrDefault("format.tags.major_brand", "").strip());
        var sourceMetadata = source.entrySet().stream().filter(entry -> persistent(entry.getKey(), ignoreTimecode))
                .filter(entry -> !(quickTime && entry.getKey().endsWith(".tags.vendor_id")
                        && "FFMP".equals(entry.getValue()) && !candidate.containsKey(entry.getKey()))).toList();
        var encodedMetadata = candidate.entrySet().stream()
                .filter(entry -> persistent(entry.getKey(), ignoreTimecode))
                .filter(entry -> source.containsKey(entry.getKey()) || !generatedTrackTag(entry, quickTime)).toList();
        return sourceMetadata.size() == encodedMetadata.size() && sourceMetadata.stream().allMatch(entry ->
                sameMetadataValue(entry.getKey(), entry.getValue(), candidate.get(entry.getKey())));
    }

    private static boolean generatedTrackTag(Map.Entry<String, String> entry, boolean quickTime) {
        return entry.getKey().endsWith(".tags.handler_name") && DEFAULT_HANDLERS.contains(entry.getValue())
                || quickTime && entry.getKey().endsWith(".tags.language") && "und".equals(entry.getValue());
    }

    private static boolean sameMetadataValue(String key, String source, String candidate) {
        if (source.equals(candidate)) {
            return true;
        }
        if (candidate == null || !key.equals("format.tags.location") && !key.startsWith("format.tags.location_")) {
            return false;
        }
        var original = LOCATION.matcher(source);
        var encoded = LOCATION.matcher(candidate);
        if (!original.matches() || !encoded.matches()) {
            return false;
        }
        for (int i = 1; i <= original.groupCount(); i++) {
            String left = original.group(i);
            String right = encoded.group(i);
            if (!Objects.equals(left, right) && (left == null || right == null
                    || new BigDecimal(left).compareTo(new BigDecimal(right)) != 0)) {
                return false;
            }
        }
        return true;
    }

    private static boolean persistent(String key, boolean ignoreTimecode) {
        if (ignoreTimecode && key.endsWith(".tags.timecode")) {
            return false;
        }
        return key.contains(".disposition.") || key.startsWith("chapters.")
                || key.contains(".tags.") && !key.endsWith(".tags.encoder") && !GENERATED_TAGS.contains(key);
    }

    private static void verifySubtitle(Path ffprobe, Path input, int sourceTrack, Path candidate, int candidateTrack,
                                       Path work) throws IOException {
        Path sourcePackets = Files.createTempFile(work, "source-subtitles-", ".txt");
        try {
            Path candidatePackets = Files.createTempFile(work, "candidate-subtitles-", ".txt");
            try {
                subtitlePackets(ffprobe, input, sourceTrack, sourcePackets, work);
                subtitlePackets(ffprobe, candidate, candidateTrack, candidatePackets, work);
                if (Files.mismatch(sourcePackets, candidatePackets) != -1) {
                    throw failure("video_subtitles_changed", candidate);
                }
            } finally {
                Files.deleteIfExists(candidatePackets);
            }
        } finally {
            Files.deleteIfExists(sourcePackets);
        }
    }

    private static void subtitlePackets(Path ffprobe, Path video, int track, Path report, Path work) throws IOException {
        var result = ToolProcess.run(ffprobe, List.of("-v", "error", "-select_streams", Integer.toString(track),
                "-show_packets", "-show_data_hash", "sha256", "-show_entries", "packet=pts,dts,duration,data_hash",
                "-of", "compact=p=0", "-o", report.toString(), video.toString()), work, TIMEOUT);
        if (result.exitCode() != 0 || !result.stderr().text().isBlank()) {
            throw failure("video_subtitle_verification_failed", video);
        }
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

    static VideoQualityGate.Scores vmaf(Path ffmpeg, Path input, Path candidate, Path work, int frames, int cpu) throws IOException {
        Path scratch = Files.createTempDirectory(work, "vmaf-");
        Path log = scratch.resolve("frames.csv");
        try {
            String decodeThreads = Integer.toString(Math.max(1, cpu / 6));
            String filterThreads = Integer.toString(Math.max(1, cpu / 6));
            int metricThreads = Math.max(1, cpu - 3 * (cpu / 6));
            String graph = "[0:v]" + VMAF_NORMALIZATION + "[candidate];[1:v]" + VMAF_NORMALIZATION + "[reference];"
                    + "[candidate][reference]libvmaf=model=version=" + VideoQualityGate.VMAF_MODEL
                    + ":log_fmt=csv:log_path=frames.csv:n_threads=" + metricThreads + ":n_subsample=1:shortest=1:repeatlast=0";
            var result = ToolProcess.run(ffmpeg, List.of("-v", "error", "-nostdin", "-xerror", "-threads", decodeThreads, "-i", candidate.toString(),
                    "-threads", decodeThreads, "-i", input.toString(), "-filter_complex_threads", filterThreads, "-filter_complex", graph, "-an",
                    "-fps_mode", "passthrough", "-enc_time_base", "filter", "-f", "null", "-"),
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
