package archivecompressor.engine;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class VideoQualityGateTest {
    @TempDir
    Path temporary;

    @Test
    void requiresSavingsAndBothVmafThresholds() {
        assertTrue(VideoQualityGate.passes(101, 85, new VideoQualityGate.Scores(80, 80)));
        assertFalse(VideoQualityGate.passes(101, 86, new VideoQualityGate.Scores(80, 80)));
        assertFalse(VideoQualityGate.passes(100, 80, new VideoQualityGate.Scores(79.99, 80)));
        assertFalse(VideoQualityGate.passes(100, 80, new VideoQualityGate.Scores(95, 79.99)));
        assertFalse(VideoQualityGate.passes(100, 80, new VideoQualityGate.Scores(Double.NaN, 90)));
    }

    @Test
    void retainsThePreviousThresholdForResumedJobs() {
        var scores = new VideoQualityGate.Scores(89, 85);
        assertTrue(VideoQualityGate.passes(100, 80, scores));
        assertFalse(VideoQualityGate.passes(100, 80, scores, 90));
    }

    @Test
    void calculatesNearestRankAndRequiresAnOrderedScoreForEveryFrame() throws Exception {
        Path log = temporary.resolve("vmaf.csv");
        var csv = new StringBuilder("Frame,integer_adm2,vmaf,\n");
        for (int i = 0; i < 21; i++) {
            double score = i == 5 ? 82 : i == 8 ? 90 : 98;
            csv.append(i).append(",1,").append(score).append(",\n");
        }
        Files.writeString(log, csv);

        assertEquals(90, VideoQualityGate.read(log, 21).percentile05());
        assertEquals(96.857142857, VideoQualityGate.read(log, 21).mean(), 0.000001);
        assertThrows(IOException.class, () -> VideoQualityGate.read(log, 22));
        assertThrows(IOException.class, () -> VideoQualityGate.read(log, 20));
        Files.writeString(log, csv.toString().replace("8,1,90.0", "7,1,90.0"));
        assertThrows(IOException.class, () -> VideoQualityGate.read(log, 21));
    }
}
