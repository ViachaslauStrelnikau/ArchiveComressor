package archivecompressor.engine;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HexFormat;
import static org.junit.jupiter.api.Assertions.*;

class Jpeg2000InfoTest {
    @TempDir Path temporary;

    @Test
    void acceptsEightBitSrgbAndTheAgreedUnknownMetadata() throws Exception {
        var image = Jpeg2000Info.inspect(jp2(0, 3, 7, true, false));
        assertEquals(320, image.width());
        assertEquals(240, image.height());
        assertTrue(image.discardedUnknownMetadata());
        assertEquals(java.util.List.of("4142"), image.comments());
    }

    @Test
    void rejectsUnknownColorAlphaHighBitDepthAndUnrecognizedBoxes() throws Exception {
        assertThrows(VerifiedCopy.CopyFailure.class, () -> Jpeg2000Info.inspect(jp2(1, 3, 7, false, false)));
        assertThrows(VerifiedCopy.CopyFailure.class, () -> Jpeg2000Info.inspect(jp2(0, 4, 7, false, false)));
        assertThrows(VerifiedCopy.CopyFailure.class, () -> Jpeg2000Info.inspect(jp2(0, 3, 15, false, false)));
        assertThrows(VerifiedCopy.CopyFailure.class, () -> Jpeg2000Info.inspect(jp2(0, 3, 7, false, true)));
    }

    @Test
    void rejectsTruncatedBoxes() throws Exception {
        Path file = jp2(0, 3, 7, false, false);
        byte[] bytes = Files.readAllBytes(file);
        Files.write(file, java.util.Arrays.copyOf(bytes, bytes.length - 1));
        assertThrows(java.io.IOException.class, () -> Jpeg2000Info.inspect(file));
    }

    @Test
    void preservesCommentsFromTileHeaders() throws Exception {
        var image = Jpeg2000Info.inspect(jp2(0, 3, 7, false, false, true));
        assertEquals(java.util.List.of("4142", "4344"), image.comments());
    }

    @Test
    void planningAccountsForDecodedTemporaryFilesWithoutWritingOutput() throws Exception {
        Path input = Files.createDirectory(temporary.resolve("Вход"));
        Path file = Files.copy(jp2(0, 3, 7, false, false), input.resolve("photo.jp2"));
        Path output = temporary.resolve("Выход");
        var image = Jpeg2000Info.inspect(file);
        var plan = new ArchivePlanner().analyze(input, output, new Parallelism(java.util.OptionalInt.of(1)));
        assertEquals(Jpeg2000Info.reservationBytes(image, Files.size(file)), plan.temporaryBytes());
        assertFalse(Files.exists(output));
    }

    @Test
    void planningUsesCopySpaceForUnknownColor() throws Exception {
        Path input = Files.createDirectory(temporary.resolve("Вход"));
        Path file = Files.copy(jp2(1, 3, 7, false, false), input.resolve("photo.jp2"));
        var plan = new ArchivePlanner().analyze(input, temporary.resolve("Выход"), new Parallelism(java.util.OptionalInt.of(1)));
        assertEquals(Files.size(file), plan.temporaryBytes());
    }

    private Path jp2(int unknown, int components, int bits, boolean uuid, boolean extra) throws Exception {
        return jp2(unknown, components, bits, uuid, extra, false);
    }

    private Path jp2(int unknown, int components, int bits, boolean uuid, boolean extra, boolean tileComment) throws Exception {
        var file = new ByteArrayOutputStream();
        box(file, "jP  ", new byte[]{13, 10, (byte) 0x87, 10});
        box(file, "ftyp", new byte[]{'j','p','2',' ',0,0,0,0,'j','p','2',' '});
        if (uuid) box(file, "uuid", HexFormat.of().parseHex("617000deec87d511b2ed00500471fddc0102"));
        var header = new ByteArrayOutputStream();
        var image = new ByteArrayOutputStream();
        try (var data = new DataOutputStream(image)) {
            data.writeInt(240); data.writeInt(320); data.writeShort(components);
            data.writeByte(bits); data.writeByte(7); data.writeByte(unknown); data.writeByte(0);
        }
        box(header, "ihdr", image.toByteArray());
        box(header, "colr", new byte[]{1,0,0,0,0,0,16});
        if (extra) box(header, "cdef", new byte[]{0,0});
        box(file, "jp2h", header.toByteArray());
        var stream = new ByteArrayOutputStream();
        var encoded = new DataOutputStream(stream);
        encoded.writeShort(0xff4f);
        encoded.write(new byte[]{(byte) 0xff,0x64,0,6,0,1,'A','B'});
        encoded.writeShort(0xff90); encoded.writeShort(10); encoded.writeShort(0);
        encoded.writeInt(tileComment ? 22 : 14); encoded.writeByte(0); encoded.writeByte(1);
        if (tileComment) encoded.write(new byte[]{(byte) 0xff,0x64,0,6,0,1,'C','D'});
        encoded.writeShort(0xff93); encoded.writeShort(0xffd9);
        box(file, "jp2c", stream.toByteArray());
        return Files.write(Files.createTempFile(temporary, "фото ", ".jp2"), file.toByteArray());
    }

    private static void box(ByteArrayOutputStream output, String name, byte[] payload) throws Exception {
        var data = new DataOutputStream(output);
        data.writeInt(payload.length + 8); data.writeBytes(name); data.write(payload);
    }
}
