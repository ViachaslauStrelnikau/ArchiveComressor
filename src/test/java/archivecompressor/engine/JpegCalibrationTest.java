package archivecompressor.engine;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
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
    void encodesOnlyTheSelectedQualityAndScanMode() {
        assertEquals(List.of("input.jpg", "encoded.jpg", "-q", "80", "-p", "2"),
                JpegCalibration.encodingArguments(80, true));
        assertEquals(List.of("input.jpg", "encoded.jpg", "-q", "91", "-p", "0"),
                JpegCalibration.encodingArguments(91, false));
    }

    @Test
    void readsOnlyAnUnambiguousMetricValue() throws Exception {
        assertEquals(79.15, JpegCalibration.parseScore("79.1500000\r\n"));
        assertThrows(IOException.class, () -> JpegCalibration.parseScore("Output: 80.1\n80.2"));
    }

    @Test
    void streamsExactRgbSamplesInEveryExifOrientation() throws Exception {
        var image = new BufferedImage(3, 2, BufferedImage.TYPE_INT_RGB);
        for (int i = 1; i <= 6; i++) {
            image.setRGB((i - 1) % 3, (i - 1) / 3, i << 16 | 0x4020);
        }
        String[] orientedPixels = {"123456", "321654", "654321", "456123", "142536", "415263", "635241", "362514"};
        Path path = temporary.resolve("normalized.ppm");
        for (int i = 0; i < orientedPixels.length; i++) {
            JpegCalibration.normalize(image, i + 1, path);
            var expected = new ByteArrayOutputStream();
            expected.write((i < 4 ? "P6\n3 2\n255\n" : "P6\n2 3\n255\n").getBytes(StandardCharsets.US_ASCII));
            for (char pixel : orientedPixels[i].toCharArray()) {
                expected.write(new byte[]{(byte) (pixel - '0'), 0x40, 0x20});
            }
            assertArrayEquals(expected.toByteArray(), Files.readAllBytes(path), "EXIF " + (i + 1));
        }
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

    @Test
    void preservesAnUnspecifiedZeroExifOrientation() throws Exception {
        byte[] base = jpeg(16, 8);
        var tagged = new ByteArrayOutputStream();
        tagged.write(base, 0, 2);
        tagged.write(new byte[]{(byte) 0xff, (byte) 0xe1, 0, 34, 'E', 'x', 'i', 'f', 0, 0,
                'I', 'I', 42, 0, 8, 0, 0, 0, 1, 0, 0x12, 1, 3, 0, 1, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0});
        tagged.write(base, 2, base.length - 2);
        Path source = Files.write(temporary.resolve("zero-orientation.jpg"), tagged.toByteArray());
        Path encoded = Files.write(temporary.resolve("encoded-zero.jpg"), base);
        Path candidate = temporary.resolve("zero-result.jpg");
        JpegMarkers.restore(JpegMarkers.source(source), encoded, candidate);
        assertEquals(ImageMetadata.jpeg(source), ImageMetadata.jpeg(candidate));
    }

    @Test
    void preservesCompatibleAdobeColorSignalAndClearsOldEncoderFlags() throws Exception {
        byte[] base = jpeg(16, 8);
        Path source = adobeJpeg(base, 0x40, 1);
        Path encoded = Files.write(temporary.resolve("encoded-adobe.jpg"), base);
        Path output = temporary.resolve("result-adobe.jpg");

        JpegMarkers.restore(JpegMarkers.source(source), encoded, output);

        var marker = JpegMarkers.source(output).segments().stream().filter(s -> s.marker() == 0xee).findFirst().orElseThrow();
        assertArrayEquals(new byte[]{'A', 'd', 'o', 'b', 'e', 0, 100, 0, 0, 0, 0, 1}, marker.payload());
        assertEquals(16, LosslessImage.decode(output, true).getWidth());
    }

    @Test
    void rejectsUnrecognizedAdobeTransformAndFlags() throws Exception {
        byte[] base = jpeg(16, 8);
        Path encoded = Files.write(temporary.resolve("encoded-unsafe.jpg"), base);
        Path output = temporary.resolve("unsafe-result.jpg");
        var rgb = JpegMarkers.source(adobeJpeg(base, 0, 0));
        assertThrows(IOException.class, () -> JpegMarkers.restore(rgb, encoded, output));
        var unknownFlags = JpegMarkers.source(adobeJpeg(base, 0x80, 1));
        assertThrows(IOException.class, () -> JpegMarkers.restore(unknownFlags, encoded, output));
        assertFalse(Files.exists(output));
    }

    @Test
    void rejectsAdobeWhenEncodedComponentIdentifiersAreNotYcbcr() throws Exception {
        byte[] base = jpeg(16, 8);
        var source = JpegMarkers.source(adobeJpeg(base, 0x40, 1));
        byte[] changed = base.clone();
        int offset = 2;
        while (offset + 10 < changed.length) {
            int marker = Byte.toUnsignedInt(changed[offset + 1]);
            int length = Byte.toUnsignedInt(changed[offset + 2]) * 256 + Byte.toUnsignedInt(changed[offset + 3]);
            if (marker == 0xc0 || marker == 0xc1 || marker == 0xc2) {
                changed[offset + 10] = 'R';
                break;
            }
            offset += 2 + length;
        }
        Path encoded = Files.write(temporary.resolve("non-ycbcr.jpg"), changed);
        Path output = temporary.resolve("non-ycbcr-result.jpg");
        assertThrows(IOException.class, () -> JpegMarkers.restore(source, encoded, output));
        assertFalse(Files.exists(output));
    }

    @Test
    void doesNotRemoveAnExistingCandidateOnAdobeRestoreFailure() throws Exception {
        byte[] base = jpeg(16, 8);
        var source = JpegMarkers.source(adobeJpeg(base, 0x40, 1));
        Path encoded = Files.write(temporary.resolve("encoded-existing.jpg"), base);
        Path output = Files.writeString(temporary.resolve("existing-result.jpg"), "keep this file");
        assertThrows(IOException.class, () -> JpegMarkers.restore(source, encoded, output));
        assertEquals("keep this file", Files.readString(output));
    }

    private Path adobeJpeg(byte[] base, int flags, int transform) throws IOException {
        var bytes = new ByteArrayOutputStream();
        bytes.write(base, 0, 2);
        bytes.write(new byte[]{(byte) 0xff, (byte) 0xee, 0, 14, 'A', 'd', 'o', 'b', 'e', 0, 100,
                (byte) flags, 0, 0, 0, (byte) transform});
        bytes.write(base, 2, base.length - 2);
        return Files.write(Files.createTempFile(temporary, "adobe-", ".jpg"), bytes.toByteArray());
    }

    @Test
    void acceptsTheSamsungNv8PreviewOnlyInQualityMode() throws Exception {
        byte[] preview = jpeg(640, 480);
        Path source = withCameraTrailer("NV8 , VLUU NV8 ", preview, new byte[0]);

        assertTrue(ImageMetadata.validateJpegForEncoding(source));
        assertEquals("jpeg_trailing_data", assertThrows(VerifiedCopy.CopyFailure.class,
                () -> ImageMetadata.jpeg(source)).code);
    }

    @Test
    void acceptsTrailersInQualityModeAndRetainsStrictLosslessValidation() throws Exception {
        byte[] preview = jpeg(640, 480);
        Path unknownCamera = withCameraTrailer("Another camera", preview, new byte[0]);
        assertTrue(ImageMetadata.validateJpegForEncoding(unknownCamera));

        Path extraData = withCameraTrailer("NV8 , VLUU NV8 ", preview, new byte[]{1});
        assertTrue(ImageMetadata.validateJpegForEncoding(extraData));

        Path wrongDimensions = withCameraTrailer("NV8 , VLUU NV8 ", jpeg(320, 240), new byte[0]);
        assertTrue(ImageMetadata.validateJpegForEncoding(wrongDimensions));
        assertThrows(VerifiedCopy.CopyFailure.class, () -> ImageMetadata.jpeg(unknownCamera));
    }

    @Test
    void omitsMpfWhenRestoringQualityModeMetadata() throws Exception {
        byte[] base = jpeg(16, 8);
        var tagged = new ByteArrayOutputStream();
        tagged.write(base, 0, 2);
        tagged.write(new byte[]{(byte) 0xff, (byte) 0xe2, 0, 10, 'M', 'P', 'F', 0, 1, 2, 3, 4});
        tagged.write(base, 2, base.length - 2);
        Path source = Files.write(temporary.resolve("mpf.jpg"), tagged.toByteArray());
        Path encoded = Files.write(temporary.resolve("encoded.jpg"), base);
        Path output = temporary.resolve("output.jpg");
        ImageMetadata.validateJpegForEncoding(source);
        JpegMarkers.restore(JpegMarkers.source(source), encoded, output);
        assertArrayEquals(base, Files.readAllBytes(output));
        assertThrows(VerifiedCopy.CopyFailure.class, () -> ImageMetadata.jpeg(source));
        ImageMetadata.jpeg(output);
    }

    private Path withCameraTrailer(String model, byte[] preview, byte[] extra) throws IOException {
        byte[] makeTag = "SAMSUNG TECHWIN\0".getBytes(StandardCharsets.US_ASCII);
        byte[] modelTag = (model + "\0").getBytes(StandardCharsets.US_ASCII);
        int dataOffset = 8 + 2 + 2 * 12 + 4;
        var tiff = ByteBuffer.allocate(dataOffset + makeTag.length + modelTag.length).order(ByteOrder.LITTLE_ENDIAN);
        tiff.putShort((short) 0x4949).putShort((short) 42).putInt(8).putShort((short) 2);
        tiff.putShort((short) 0x010f).putShort((short) 2).putInt(makeTag.length).putInt(dataOffset);
        tiff.putShort((short) 0x0110).putShort((short) 2).putInt(modelTag.length).putInt(dataOffset + makeTag.length);
        tiff.putInt(0).put(makeTag).put(modelTag);

        byte[] primary = jpeg(1280, 960);
        var path = Files.createTempFile(temporary, "Фото с превью ", ".jpg");
        try (var file = new DataOutputStream(Files.newOutputStream(path))) {
            file.writeShort(0xffd8);
            file.writeShort(0xffe1);
            file.writeShort(2 + 6 + tiff.capacity());
            file.writeBytes("Exif\0\0");
            file.write(tiff.array());
            file.write(primary, 2, primary.length - 2);
            file.write(new byte[15]);
            file.write(preview);
            file.write(extra);
        }
        return path;
    }

    private static byte[] jpeg(int width, int height) throws IOException {
        var bytes = new ByteArrayOutputStream();
        ImageIO.write(new BufferedImage(width, height, BufferedImage.TYPE_INT_RGB), "JPEG", bytes);
        return bytes.toByteArray();
    }
}
