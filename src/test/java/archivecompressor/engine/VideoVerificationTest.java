package archivecompressor.engine;

import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertEquals;

class VideoVerificationTest {
    @Test
    void fastTimingRequiresEqualPositiveDurationAndReportedFrameCount() {
        var original = Map.of("format.duration", "1.000000", "streams.stream.1.nb_frames", "25");
        assertTrue(VideoVerification.matchesFastTiming(original, 1,
                Map.of("format.duration", "1.0", "streams.stream.0.nb_frames", "25"), 0));
        assertFalse(VideoVerification.matchesFastTiming(original, 1,
                Map.of("format.duration", "0.960000", "streams.stream.0.nb_frames", "25"), 0));
        assertFalse(VideoVerification.matchesFastTiming(original, 1,
                Map.of("format.duration", "1.0", "streams.stream.0.nb_frames", "24"), 0));
        assertFalse(VideoVerification.matchesFastTiming(original, 1, Map.of("format.duration", "1.0"), 0));
    }

    @Test
    void preservesColorDescriptionWhenOnlyTheRangeIsUnspecified() {
        var source = new HashMap<>(Map.of("streams.stream.0.color_range", "unknown",
                "streams.stream.0.color_space", "bt709", "streams.stream.0.color_transfer", "bt709",
                "streams.stream.0.color_primaries", "bt709"));
        var candidate = new HashMap<>(source);
        candidate.put("streams.stream.0.color_range", "tv");
        candidate.put("streams.stream.0.codec_tag_string", "hvc1");
        var rate = new VideoProbe.Rate(30, 1);
        var video = new VideoProbe.Candidate(0, List.of(), List.of(), 320, 240, rate, rate, false);
        assertFalse(VideoVerification.matchesMetadata(source, candidate, video, false));
        assertTrue(VideoVerification.matchesMetadata(source, candidate, video, false, true));
        candidate.put("streams.stream.0.color_space", "smpte170m");
        assertFalse(VideoVerification.matchesMetadata(source, candidate, video, false, true));
    }

    @Test
    void acceptsTheDecoderDefaultOnlyWhenAbsentHevcSignalingWasVerified() {
        String range = "streams.stream.0.color_range";
        var source = new HashMap<>(Map.of(range, "unknown"));
        var candidate = new HashMap<>(Map.of(range, "tv", "streams.stream.0.codec_tag_string", "hvc1"));
        var rate = new VideoProbe.Rate(30, 1);
        var video = new VideoProbe.Candidate(0, List.of(), List.of(), 320, 240, rate, rate, false);

        assertFalse(VideoVerification.matchesMetadata(source, candidate, video, false));
        assertTrue(VideoVerification.matchesMetadata(source, candidate, video, false, true));
        candidate.put(range, "pc");
        assertFalse(VideoVerification.matchesMetadata(source, candidate, video, false, true));
        source.put(range, "pc");
        candidate.put(range, "tv");
        assertFalse(VideoVerification.matchesMetadata(source, candidate, video, false, true));
    }

    @Test
    void allowsOnlyExpectedTrackDefaultsWhenConvertingQuickTime() {
        var source = new HashMap<>(Map.of("format.tags.major_brand", "qt  ", "streams.stream.0.tags.vendor_id", "FFMP"));
        var candidate = new HashMap<>(Map.of("format.tags.major_brand", "isom", "streams.stream.0.tags.language", "und",
                "streams.stream.0.codec_tag_string", "hvc1"));
        var rate = new VideoProbe.Rate(30, 1);
        var video = new VideoProbe.Candidate(0, List.of(), List.of(), 320, 240, rate, rate, false);

        assertTrue(VideoVerification.matchesMetadata(source, candidate, video, false));
        source.put("streams.stream.0.tags.vendor_id", "appl");
        assertFalse(VideoVerification.matchesMetadata(source, candidate, video, false));
        source.put("streams.stream.0.tags.vendor_id", "FFMP");
        candidate.put("streams.stream.0.tags.language", "eng");
        assertFalse(VideoVerification.matchesMetadata(source, candidate, video, false));
    }

    @Test
    void requiresPreservedResolutionAudioTimingAndUserMetadata() {
        var source = Map.of("format.tags.title", "original title", "format.tags.encoder", "old tool",
                "streams.stream.0.width", "1920", "streams.stream.0.height", "1080",
                "streams.stream.0.color_range", "pc", "streams.stream.1.codec_name", "aac",
                "streams.stream.1.tags.language", "rus", "streams.stream.1.start_pts", "0");
        var candidate = new HashMap<>(source);
        candidate.put("format.tags.encoder", "new tool");
        candidate.put("streams.stream.0.codec_tag_string", "hvc1");
        var stream = new VideoProbe.Candidate(0, List.of(1), List.of(), 1920, 1080,
                new VideoProbe.Rate(25, 1), new VideoProbe.Rate(1, 1000), false);

        assertTrue(VideoVerification.matchesMetadata(source, candidate, stream, false));
        for (String key : List.of("format.tags.title", "streams.stream.0.color_range",
                "streams.stream.0.width", "streams.stream.1.start_pts", "streams.stream.1.tags.language")) {
            String original = candidate.put(key, "changed");
            assertFalse(VideoVerification.matchesMetadata(source, candidate, stream, false), key);
            candidate.put(key, original);
        }
    }

    @Test
    void verifiesSubtitleMetadataAfterRenumberingAndIgnoresOnlyAuthorizedTimecode() {
        var rate = new VideoProbe.Rate(25, 1);
        var original = new VideoProbe.Candidate(0, List.of(), List.of(2), 1920, 1080, rate, rate, true);
        var encoded = new VideoProbe.Candidate(0, List.of(), List.of(1), 1920, 1080, rate, rate, false);
        var source = VideoVerification.remap(Map.of("streams.stream.1.tags.handler_name", "Timecode",
                "streams.stream.2.codec_name", "mov_text", "streams.stream.2.time_base", "1/1000",
                "streams.stream.2.tags.language", "eng", "format.tags.timecode", "00:00:10:00"), original);
        assertEquals("eng", source.get("streams.stream.1.tags.language"));
        var result = new HashMap<>(source);
        result.remove("format.tags.timecode");
        result.put("streams.stream.0.codec_tag_string", "hvc1");
        assertTrue(VideoVerification.matchesMetadata(source, result, encoded, true));
        assertFalse(VideoVerification.matchesMetadata(source, result, encoded, false));
        result.put("streams.stream.1.time_base", "1/2000");
        assertFalse(VideoVerification.matchesMetadata(source, result, encoded, true));
    }

    @Test
    void acceptsEquivalentGpsFormattingAndOnlyStandardGeneratedHandlers() {
        var source = Map.of("format.tags.location", "+12.3456+98.7654", "format.tags.location____", "+12.3456+98.7654");
        var result = new HashMap<>(Map.of("format.tags.location", "+12.3456+098.7654/",
                "format.tags.location____", "+12.3456+098.7654/",
                "streams.stream.0.codec_tag_string", "hvc1", "streams.stream.0.tags.handler_name", "VideoHandler"));
        var rate = new VideoProbe.Rate(25, 1);
        var video = new VideoProbe.Candidate(0, List.of(), List.of(), 1920, 1080, rate, rate, false);
        assertTrue(VideoVerification.matchesMetadata(source, result, video, false));
        result.put("format.tags.location", "+12.3456+098.7655/");
        assertFalse(VideoVerification.matchesMetadata(source, result, video, false));
        result.put("format.tags.location", source.get("format.tags.location"));
        result.put("streams.stream.0.tags.handler_name", "Other handler");
        assertFalse(VideoVerification.matchesMetadata(source, result, video, false));
    }
}
