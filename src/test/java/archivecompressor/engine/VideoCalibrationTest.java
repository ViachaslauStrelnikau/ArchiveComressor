package archivecompressor.engine;

import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class VideoCalibrationTest {
    @Test
    void fastPresetChangesOnlyForNewFastJobs() {
        assertEquals("slow", VideoCalibration.preset(CompressionSettings.VideoQuality.HIGH, 1));
        assertEquals("medium", VideoCalibration.preset(CompressionSettings.VideoQuality.FAST, 3));
        assertEquals("medium", VideoCalibration.preset(CompressionSettings.VideoQuality.HIGH, 4));
        assertEquals("faster", VideoCalibration.preset(CompressionSettings.VideoQuality.FAST, 4));
    }
    @Test
    void leavesExplicitRangeAndColorDescriptionOnTheNormalEncodingPath() {
        assertTrue(VideoCalibration.hasUnspecifiedColorSignal(Map.of(
                "streams.stream.0.color_range", "unknown", "streams.stream.0.color_space", "unspecified"), 0));
        for (String range : new String[]{"tv", "pc"}) {
            assertFalse(VideoCalibration.hasUnspecifiedColorSignal(Map.of("streams.stream.0.color_range", range), 0));
        }
        assertFalse(VideoCalibration.hasUnspecifiedColorSignal(Map.of(
                "streams.stream.0.color_range", "unknown", "streams.stream.0.color_primaries", "bt709"), 0));
    }

    @Test
    void routesVideoByContainerToolAvailabilityAndDiskBudget() {
        var high = CompressionSettings.VideoQuality.HIGH;
        var original = CompressionSettings.VideoQuality.ORIGINAL;
        Path mp4 = Path.of("Пример видео.MP4");
        var file = new ArchivePlan.FileTask(mp4, mp4, 100, FileTime.fromMillis(0), ArchivePlan.Category.VIDEO);
        assertNull(CopyJob.videoCopyReason(file, high, true, 100));
        assertNull(CopyJob.videoCopyReason(file, original, false, 0));
        assertEquals("video_tool_unavailable", CopyJob.videoCopyReason(file, high, false, 100));
        assertEquals("video_insufficient_temporary_space", CopyJob.videoCopyReason(file, high, true, 99));
        Path mov = Path.of("Пример видео.MOV");
        assertNull(CopyJob.videoCopyReason(new ArchivePlan.FileTask(mov, mov, 100, file.modified(),
                ArchivePlan.Category.VIDEO), high, true, 100));
        Path avi = Path.of("Пример видео.avi");
        var other = new ArchivePlan.FileTask(avi, avi, 100, file.modified(), ArchivePlan.Category.VIDEO);
        assertEquals("video_unsupported_container", CopyJob.videoCopyReason(other, high, true, 100));
    }

}
