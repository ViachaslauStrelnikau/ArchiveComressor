package archivecompressor.engine;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class JpegCalibrationTest {
    @TempDir
    Path temporary;

    @Test
    @EnabledOnOs(OS.WINDOWS)
    void longNativeWorkingPathFallsBackOutsideTheSourceTree() throws Exception {
        Path systemTemp = Path.of(System.getProperty("java.io.tmpdir")).toRealPath();
        Path longStage = temporary.resolve("x".repeat(200));
        Path input = Files.createDirectory(temporary.resolve("Входные фото")).toRealPath();
        assertEquals(systemTemp, JpegCalibration.scratchRoot(input, longStage));
        assertThrows(VerifiedCopy.CopyFailure.class, () -> JpegCalibration.scratchRoot(systemTemp, longStage));
    }

    @Test
    void requiresBothThresholdsAndRejectsInvalidScores() {
        assertTrue(JpegCalibration.acceptable(101, 90, 79.15));
        assertFalse(JpegCalibration.acceptable(101, 91, 100));
        assertFalse(JpegCalibration.acceptable(100, 89, 79.1499));
        assertFalse(JpegCalibration.acceptable(100, 89, Double.NaN));
        assertFalse(JpegCalibration.acceptable(100, 89, 100.1));
    }

    @Test
    void readsOnlyAnUnambiguousMetricValue() throws Exception {
        assertEquals(79.15, JpegCalibration.parseScore("79.1500000\r\n"));
        assertThrows(IOException.class, () -> JpegCalibration.parseScore("Output: 80.1\n80.2"));
    }

    @Test
    void normalizesQuarterTurnWithExactPixelsAndOriginalDimensionsSwapped() throws Exception {
        var image = new BufferedImage(3, 2, BufferedImage.TYPE_INT_RGB);
        image.setRGB(0, 0, 0xffc04020);
        image.setRGB(2, 1, 0xff004080);
        Path path = temporary.resolve("rotated.png");

        JpegCalibration.normalize(image, 6, path);
        var result = ImageIO.read(path.toFile());

        assertEquals(2, result.getWidth());
        assertEquals(3, result.getHeight());
        assertEquals(0xffc04020, result.getRGB(1, 0));
        assertEquals(0xff004080, result.getRGB(0, 2));
    }

    @Test
    void restoresTheOriginalExifAndVerifiesOrientation() throws Exception {
        Path encoded = temporary.resolve("encoded.jpg");
        ImageIO.write(new BufferedImage(16, 8, BufferedImage.TYPE_INT_RGB), "JPEG", encoded.toFile());
        byte[] base = Files.readAllBytes(encoded);
        var tagged = new ByteArrayOutputStream();
        tagged.write(base, 0, 2);
        tagged.write(new byte[]{(byte) 0xff, (byte) 0xe1, 0, 34, 'E', 'x', 'i', 'f', 0, 0,
                'I', 'I', 42, 0, 8, 0, 0, 0, 1, 0, 0x12, 1, 3, 0, 1, 0, 0, 0, 6, 0, 0, 0, 0, 0, 0, 0});
        tagged.write(base, 2, base.length - 2);
        Path source = Files.write(temporary.resolve("source.jpg"), tagged.toByteArray());
        Path candidate = temporary.resolve("candidate.jpg");

        var header = JpegMarkers.source(source);
        JpegMarkers.restore(header, encoded, candidate);

        assertEquals(6, header.orientation());
        assertEquals(ImageMetadata.jpeg(source), ImageMetadata.jpeg(candidate));
        assertEquals(6, JpegMarkers.source(candidate).orientation());
        assertEquals(16, LosslessImage.decode(candidate, true).getWidth());
    }
}
