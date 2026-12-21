package archivecompressor.engine;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HexFormat;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class HevcRangeSignalTest {
    private static final HexFormat HEX = HexFormat.of();
    @TempDir Path temporary;

    @Test
    void removesOnlyTheDefaultDeclarationAndRealignsTheStopBit() throws Exception {
        assertArrayEquals(HEX.parseHex("420170"),
                HevcRangeSignal.removeDefaultRange(HEX.parseHex("4201d380"), 16, 24));
    }

    @Test
    void retainsEmulationPreventionInTheSurroundingRbsp() throws Exception {
        assertArrayEquals(HEX.parseHex("42010000030170"),
                HevcRangeSignal.removeDefaultRange(HEX.parseHex("420100000301d380"), 40, 48));
    }

    @Test
    void rejectsFullRangeColorDescriptionAndAnInvalidTraceOffset() {
        for (String nal : new String[]{"4201db80", "4201d780", "4201d380"}) {
            int offset = nal.equals("4201d380") ? 17 : 16;
            assertThrows(IOException.class, () -> HevcRangeSignal.removeDefaultRange(HEX.parseHex(nal), offset, 24));
        }
    }

    @Test
    void removesBt709SignalOnlyWhenTheExactDescriptionMatches() throws Exception {
        assertArrayEquals(HEX.parseHex("420140"),
                HevcRangeSignal.removeDefaultRange(HEX.parseHex("4201d4040406"), 16, 46, true));
        assertThrows(IOException.class, () ->
                HevcRangeSignal.removeDefaultRange(HEX.parseHex("4201d4080406"), 16, 46, true));
        assertThrows(IOException.class, () ->
                HevcRangeSignal.removeDefaultRange(HEX.parseHex("4201d4040406"), 16, 46, false));
    }

    @Test
    void preservesBt709WithoutAddingARangeFlag() throws Exception {
        byte[] source = movie("avc1", "nclc", 1, false);
        Path file = Files.write(temporary.resolve("source.mp4"), source);
        org.junit.jupiter.api.Assertions.assertTrue(HevcRangeSignal.hasUnspecifiedBt709(file));
        byte[] expected = movie("hvc1", "nclc", 1, false);
        assertArrayEquals(expected, HevcRangeSignal.rewriteColor(ByteBuffer.wrap(movie("hvc1", "nclx", 1, true))));
        assertThrows(IOException.class, () -> HevcRangeSignal.rewriteColor(ByteBuffer.wrap(movie("hvc1", "nclx", 2, true))));
        Files.write(file, movie("avc1", "nclx", 1, true));
        org.junit.jupiter.api.Assertions.assertFalse(HevcRangeSignal.hasUnspecifiedBt709(file));
    }

    private static byte[] movie(String sample, String color, int matrix, boolean range) {
        var fields = ByteBuffer.allocate(range ? 11 : 10);
        fields.put(color.getBytes(StandardCharsets.US_ASCII)).putShort((short) 1).putShort((short) 1).putShort((short) matrix);
        if (range) fields.put((byte) 0);
        byte[] colr = box("colr", fields.array());
        byte[] entry = box(sample, join(new byte[78], colr));
        byte[] descriptions = box("stsd", join(new byte[]{0, 0, 0, 0, 0, 0, 0, 1}, entry));
        return box("moov", box("trak", box("mdia", box("minf", box("stbl", descriptions)))));
    }

    private static byte[] box(String name, byte[] content) {
        return ByteBuffer.allocate(8 + content.length).putInt(8 + content.length)
                .put(name.getBytes(StandardCharsets.US_ASCII)).put(content).array();
    }

    private static byte[] join(byte[] first, byte[] second) {
        return ByteBuffer.allocate(first.length + second.length).put(first).put(second).array();
    }
}
