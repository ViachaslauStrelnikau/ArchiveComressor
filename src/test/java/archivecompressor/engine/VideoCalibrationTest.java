package archivecompressor.engine;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

class VideoCalibrationTest {
    @Test
    void samplesTheStartMiddleAndEndOrUsesOneShortClip() {
        var fps = new VideoProbe.Rate(30_000, 1_001);
        assertEquals(List.of(new VideoCalibration.Sample(0, 30), new VideoCalibration.Sample(210, 240),
                new VideoCalibration.Sample(420, 450)), VideoCalibration.samples(450, fps));
        assertEquals(List.of(new VideoCalibration.Sample(0, 55)), VideoCalibration.samples(55, fps));
    }
}
