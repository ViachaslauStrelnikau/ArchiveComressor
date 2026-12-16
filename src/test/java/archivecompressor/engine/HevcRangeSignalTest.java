package archivecompressor.engine;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.HexFormat;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class HevcRangeSignalTest {
    private static final HexFormat HEX = HexFormat.of();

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
}
