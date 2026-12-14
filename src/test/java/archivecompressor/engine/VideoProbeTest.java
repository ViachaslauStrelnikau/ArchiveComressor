package archivecompressor.engine;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class VideoProbeTest {
    private static final String MP4 = """
            streams.stream.0.index=0
            streams.stream.0.codec_name="h264"
            streams.stream.0.codec_type="video"
            streams.stream.0.width=1920
            streams.stream.0.height=1080
            streams.stream.0.pix_fmt="yuv420p"
            streams.stream.0.field_order="progressive"
            streams.stream.0.r_frame_rate="30/1"
            streams.stream.0.avg_frame_rate="60/2"
            streams.stream.0.time_base="1/15360"
            streams.stream.0.disposition.attached_pic=0
            streams.stream.1.index=1
            streams.stream.1.codec_name="aac"
            streams.stream.1.codec_type="audio"
            streams.stream.1.disposition.attached_pic=0
            format.nb_streams=2
            format.format_name="mov,mp4,m4a,3gp,3g2,mj2"
            """;

    @TempDir
    Path temporary;

    @Test
    void admitsOnlySupportedTracksAndSdrProgressiveVideoForTimelineVerification() throws Exception {
        var result = VideoProbe.classify(MP4).orElseThrow();
        assertEquals(List.of(1), result.audioTracks());
        assertEquals(new VideoProbe.Rate(30, 1), result.rate());
        assertTrue(VideoProbe.classify(MP4.replace("\"aac\"", "\"tmcd\"").replace("\"audio\"", "\"data\"")).isEmpty());
        assertTrue(VideoProbe.classify(MP4.replace("yuv420p", "yuv420p10le")).isEmpty());
        assertTrue(VideoProbe.classify(MP4 + "streams.stream.0.color_transfer=\"smpte2084\"\n").isEmpty());
        assertTrue(VideoProbe.classify(MP4.replace("60/2", "59/2")).isEmpty());
    }

    @Test
    void checksEveryTimestampAndRejectsAnInterlacedOrVariableFrame() throws Exception {
        var timeline = temporary.resolve("frames.txt");
        String report = """
                best_effort_timestamp=7|interlaced_frame=0|
                best_effort_timestamp=40|interlaced_frame=0
                best_effort_timestamp=74|interlaced_frame=0
                best_effort_timestamp=107|interlaced_frame=0
                """;
        var frameRate = new VideoProbe.Rate(30, 1);
        var timeBase = new VideoProbe.Rate(1, 1000);
        Files.writeString(timeline, report);
        var original = VideoTimeline.read(timeline, frameRate, timeBase).orElseThrow();
        assertEquals(4, original.frames());
        Files.writeString(timeline, report.replace("timestamp=40", "timestamp=41"));
        var rounded = VideoTimeline.read(timeline, frameRate, timeBase).orElseThrow();
        assertNotEquals(original.timestampsSha256(), rounded.timestampsSha256());

        Files.writeString(timeline, report.replace("timestamp=74", "timestamp=81"));
        assertTrue(VideoTimeline.read(timeline, frameRate, timeBase).isEmpty());
        Files.writeString(timeline, report.replace("timestamp=74|interlaced_frame=0", "timestamp=74|interlaced_frame=1"));
        assertTrue(VideoTimeline.read(timeline, frameRate, timeBase).isEmpty());
    }

    @Test
    void skipsKnownDataTracksWhileRetainingTextSubtitles() throws Exception {
        String report = MP4.replace("format.nb_streams=2", "format.nb_streams=4") + """
                streams.stream.2.index=2
                streams.stream.2.codec_type="data"
                streams.stream.2.codec_tag_string="tmcd"
                streams.stream.2.disposition.attached_pic=0
                streams.stream.3.index=3
                streams.stream.3.codec_type="subtitle"
                streams.stream.3.codec_name="mov_text"
                streams.stream.3.disposition.attached_pic=0
                """;
        var source = VideoProbe.classify(report).orElseThrow();
        assertEquals(List.of(0, 1, 3), source.mediaTracks());
        assertEquals(List.of(3), source.subtitleTracks());
        assertTrue(source.hasTimecode());
        assertTrue(VideoProbe.classify(report.replace("tmcd", "priv")).isPresent());
        assertTrue(VideoProbe.classify(report.replace("tmcd", "binx")).isEmpty());
    }
}
