package archivecompressor.engine;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

class VideoCalibrationTest {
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
        var other = new ArchivePlan.FileTask(mov, mov, 100, file.modified(), ArchivePlan.Category.VIDEO);
        assertEquals("video_unsupported_container", CopyJob.videoCopyReason(other, high, true, 100));
    }

    @Test
    void samplesTheStartMiddleAndEndOrUsesOneShortClip() {
        var fps = new VideoProbe.Rate(30_000, 1_001);
        assertEquals(List.of(new VideoCalibration.Sample(0, 30), new VideoCalibration.Sample(210, 240),
                new VideoCalibration.Sample(420, 450)), VideoCalibration.samples(450, fps));
        assertEquals(List.of(new VideoCalibration.Sample(0, 55)), VideoCalibration.samples(55, fps));
    }
}
