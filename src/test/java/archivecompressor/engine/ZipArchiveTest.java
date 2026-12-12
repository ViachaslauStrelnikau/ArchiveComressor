package archivecompressor.engine;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class ZipArchiveTest {
    @TempDir
    Path temporary;

    @Test
    void verifiesExactUnicodeEntryNameAndContents() throws Exception {
        var expected = Map.of("Счёт 01.txt", original("invoice"));

        ZipArchive.verifyMembers(archive("Счёт 01.txt", "invoice"), temporary, expected);

        assertEquals("zip_unexpected_entry", assertThrows(VerifiedCopy.CopyFailure.class,
                () -> ZipArchive.verifyMembers(archive("folder/Счёт 01.txt", "invoice"), temporary, expected)).code);
        assertEquals("zip_checksum_mismatch", assertThrows(VerifiedCopy.CopyFailure.class,
                () -> ZipArchive.verifyMembers(archive("Счёт 01.txt", "changed"), temporary, expected)).code);
    }

    @Test
    void rejectsMissingEntries() throws Exception {
        var original = original("record");
        var expected = Map.of("present.txt", original, "missing.txt", original);

        assertEquals("zip_missing_entry", assertThrows(VerifiedCopy.CopyFailure.class,
                () -> ZipArchive.verifyMembers(archive("present.txt", "record"), temporary, expected)).code);
    }

    private ZipArchive.Original original(String text) throws Exception {
        Path file = Files.writeString(temporary.resolve("source.txt"), text);
        return new ZipArchive.Original(Files.size(file), VerifiedCopy.hash(file));
    }

    private Path archive(String name, String content) throws Exception {
        Path file = Files.createTempFile(temporary, "test-", ".zip");
        try (var zip = new ZipOutputStream(Files.newOutputStream(file))) {
            zip.putNextEntry(new ZipEntry(name));
            zip.write(content.getBytes(StandardCharsets.UTF_8));
            zip.closeEntry();
        }
        return file;
    }
}
