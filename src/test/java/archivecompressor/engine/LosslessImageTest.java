package archivecompressor.engine;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.zip.CRC32;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class LosslessImageTest {
    @TempDir
    Path temporary;

    @Test
    void checksPngPixelsAtSixteenBitPrecision() throws Exception {
        var image = new BufferedImage(4, 4, BufferedImage.TYPE_USHORT_GRAY);
        image.getRaster().setSample(1, 1, 0, 257);
        Path original = write(image, "original.png", "PNG");
        var metadata = ImageMetadata.png(original);
        var decoded = LosslessImage.decode(original, false);

        LosslessImage.verifyCandidate(original, false, metadata, decoded);
        image.getRaster().setSample(1, 1, 0, 258);
        Path changed = write(image, "changed.png", "PNG");

        assertEquals("image_pixels_mismatch", assertThrows(VerifiedCopy.CopyFailure.class,
                () -> LosslessImage.verifyCandidate(changed, false, metadata, decoded)).code);
    }

    @Test
    void requiresPngMetadataAndRejectsAnimation() throws Exception {
        var image = new BufferedImage(4, 4, BufferedImage.TYPE_INT_ARGB);
        Path original = write(image, "original.png", "PNG");
        Path tagged = withPngChunk(original, "tagged.png", "tEXt", "Key\0Value".getBytes(StandardCharsets.US_ASCII));
        Path animated = withPngChunk(original, "animated.png", "acTL", new byte[8]);

        assertEquals("image_metadata_mismatch", assertThrows(VerifiedCopy.CopyFailure.class,
                () -> LosslessImage.verifyCandidate(original, false, ImageMetadata.png(tagged),
                        LosslessImage.decode(tagged, false))).code);
        assertEquals("image_unsupported_format", assertThrows(VerifiedCopy.CopyFailure.class,
                () -> ImageMetadata.png(animated)).code);
    }

    @Test
    void checksJpegMarkersAndRejectsTrailingImages() throws Exception {
        var image = new BufferedImage(8, 8, BufferedImage.TYPE_INT_RGB);
        Path original = write(image, "original.jpg", "JPEG");
        LosslessImage.verifyCandidate(original, true, ImageMetadata.jpeg(original), LosslessImage.decode(original, true));

        byte[] source = Files.readAllBytes(original);
        var output = new ByteArrayOutputStream();
        output.write(source, 0, 2);
        output.write(new byte[]{(byte) 0xff, (byte) 0xfe, 0, 3, 'a'});
        output.write(source, 2, source.length - 2);
        Path tagged = Files.write(temporary.resolve("comment.jpg"), output.toByteArray());
        assertEquals("image_metadata_mismatch", assertThrows(VerifiedCopy.CopyFailure.class,
                () -> LosslessImage.verifyCandidate(tagged, true, ImageMetadata.jpeg(original),
                        LosslessImage.decode(original, true))).code);

        output.write(source);
        Path multiple = Files.write(temporary.resolve("multiple.jpg"), output.toByteArray());
        assertEquals("jpeg_trailing_data", assertThrows(VerifiedCopy.CopyFailure.class,
                () -> ImageMetadata.jpeg(multiple)).code);
    }

    @Test
    void restoresJpegMarkerOrderOnlyWhenThePayloadsMatch() throws Exception {
        var image = new BufferedImage(8, 8, BufferedImage.TYPE_INT_RGB);
        Path base = write(image, "base.jpg", "JPEG");
        Path source = withComments(base, "source.jpg", 'a', 'b');
        Path reordered = withComments(base, "reordered.jpg", 'b', 'a');
        Path changed = withComments(base, "changed.jpg", 'b', 'c');
        var metadata = ImageMetadata.jpeg(source);
        var decoded = LosslessImage.decode(source, true);

        LosslessImage.verifyCandidate(reordered, true, metadata, decoded, source);
        assertEquals(metadata, ImageMetadata.jpeg(reordered));
        assertEquals("image_metadata_mismatch", assertThrows(VerifiedCopy.CopyFailure.class,
                () -> LosslessImage.verifyCandidate(changed, true, metadata, decoded, source)).code);
    }

    private Path withComments(Path base, String name, char first, char second) throws Exception {
        byte[] source = Files.readAllBytes(base);
        var output = new ByteArrayOutputStream();
        output.write(source, 0, 2);
        for (char comment : new char[]{first, second}) {
            output.write(new byte[]{(byte) 0xff, (byte) 0xfe, 0, 3, (byte) comment});
        }
        output.write(source, 2, source.length - 2);
        return Files.write(temporary.resolve(name), output.toByteArray());
    }

    private Path write(BufferedImage image, String name, String format) throws Exception {
        Path path = temporary.resolve(name);
        ImageIO.write(image, format, path.toFile());
        return path;
    }

    private Path withPngChunk(Path source, String name, String type, byte[] payload) throws Exception {
        byte[] original = Files.readAllBytes(source);
        byte[] chunkType = type.getBytes(StandardCharsets.US_ASCII);
        var crc = new CRC32();
        crc.update(chunkType);
        crc.update(payload);
        Path target = temporary.resolve(name);
        try (var output = new DataOutputStream(Files.newOutputStream(target))) {
            int beforeEnd = original.length - 12;
            output.write(original, 0, beforeEnd);
            output.writeInt(payload.length);
            output.write(chunkType);
            output.write(payload);
            output.writeInt((int) crc.getValue());
            output.write(original, beforeEnd, 12);
        }
        return target;
    }
}
