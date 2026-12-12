package archivecompressor.engine;

import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class VideoVerificationTest {
    @Test
    void requiresPreservedResolutionAudioTimingAndUserMetadata() {
        var source = Map.of("format.tags.title", "original title", "format.tags.encoder", "old tool",
                "streams.stream.0.width", "1920", "streams.stream.0.height", "1080",
                "streams.stream.0.color_range", "pc", "streams.stream.1.codec_name", "aac",
                "streams.stream.1.tags.language", "rus", "streams.stream.1.start_pts", "0");
        var candidate = new HashMap<>(source);
        candidate.put("format.tags.encoder", "new tool");
        candidate.put("streams.stream.0.codec_tag_string", "hvc1");
        var stream = new VideoProbe.Candidate(0, List.of(1), 1920, 1080,
                new VideoProbe.Rate(25, 1), new VideoProbe.Rate(1, 1000));

        assertTrue(VideoVerification.matchesMetadata(source, candidate, stream));
        for (String key : List.of("format.tags.title", "streams.stream.0.color_range",
                "streams.stream.0.width", "streams.stream.1.start_pts", "streams.stream.1.tags.language")) {
            String original = candidate.put(key, "changed");
            assertFalse(VideoVerification.matchesMetadata(source, candidate, stream), key);
            candidate.put(key, original);
        }
    }
}
