package archivecompressor.engine;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.OptionalInt;
import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

class Jpeg2000ConversionTest {
    @TempDir Path temporary;

    @Test
    void stopsDuringConversionAndResumesWithoutLosingTheSource() throws Exception {
        assumeTrue(System.getProperty("os.name").startsWith("Windows"));
        assumeTrue(Files.getFileStore(temporary).type().equalsIgnoreCase("NTFS"));
        Path tools = NativeTools.configuredDirectory();
        assumeTrue(NativeTools.jpeg2000Available(NativeTools.inspect(tools)));
        Path input = Files.createDirectory(temporary.resolve("Входные фото"));
        var generate = ToolProcess.run(tools.resolve("ffmpeg.exe"), List.of("-v", "error", "-f", "lavfi", "-i",
                "testsrc=size=320x240:rate=1", "-frames:v", "1", "-pix_fmt", "rgb24", "-c:v", "libopenjpeg",
                "-irreversible", "0", "-threads", "1", "photo.jp2"), input, Duration.ofMinutes(1));
        assertEquals(0, generate.exitCode());
        String originalHash = VerifiedCopy.hash(input.resolve("photo.jp2"));
        Path output = temporary.resolve("Результат");
        var cancel = new CopyJob.Cancellation();
        var engine = new CopyJob(event -> {
            if (event instanceof JobEvent.Progress progress && progress.stage().equals("jp2_convert")) cancel.stop();
        }, true);
        var settings = new CompressionSettings(OptionalInt.of(80), CompressionSettings.VideoQuality.ORIGINAL, true, true, false);

        var stopped = engine.start(input, output, settings, new Parallelism(OptionalInt.of(1)), "test", cancel);

        assertEquals("stopped", stopped.state());
        assertFalse(Files.exists(output.resolve("photo.jpg")));
        assertEquals(originalHash, VerifiedCopy.hash(input.resolve("photo.jp2")));
        var resumed = new CopyJob(event -> {}, true).resume(output);
        assertEquals("completed", resumed.state());
        assertEquals(1, resumed.optimized());
        assertTrue(Files.isRegularFile(output.resolve("photo.jpg")));
        assertEquals(originalHash, VerifiedCopy.hash(input.resolve("photo.jp2")));
    }

    @Test
    void convertsKnownSrgbWithoutOverwritingAnExistingJpegAndCopiesInLosslessMode() throws Exception {
        assumeTrue(System.getProperty("os.name").startsWith("Windows"));
        assumeTrue(Files.getFileStore(temporary).type().equalsIgnoreCase("NTFS"));
        Path tools = NativeTools.configuredDirectory();
        assumeTrue(NativeTools.videoAvailable(NativeTools.inspect(tools)));
        assumeTrue(Files.isRegularFile(tools.resolve("cjpegli.exe")) && Files.isRegularFile(tools.resolve("ssimulacra2.exe")));
        assumeTrue(JpegCalibration.matches(tools.resolve("cjpegli.exe"), true));
        assumeTrue(JpegCalibration.matches(tools.resolve("ssimulacra2.exe"), false));
        Path input = Files.createDirectory(temporary.resolve("Входные фото"));
        var generate = ToolProcess.run(tools.resolve("ffmpeg.exe"), List.of("-v", "error", "-f", "lavfi", "-i",
                "testsrc=size=320x240:rate=1", "-frames:v", "1", "-pix_fmt", "rgb24", "-c:v", "libopenjpeg",
                "-irreversible", "0", "-threads", "1", "photo.jp2"), input, Duration.ofMinutes(1));
        assertEquals(0, generate.exitCode());
        var sourceInfo = Jpeg2000Info.inspect(input.resolve("photo.jp2"));
        assertFalse(sourceInfo.comments().isEmpty());
        Files.writeString(input.resolve("PHOTO.JPG"), "existing original");
        Path output = temporary.resolve("Сжатые фото");
        var settings = new CompressionSettings(OptionalInt.of(80), CompressionSettings.VideoQuality.ORIGINAL, true, true, false);

        var result = new CopyJob(event -> {}, true).start(input, output, settings, new Parallelism(OptionalInt.of(1)), "test");

        assertEquals(0, result.errors());
        assertTrue(Files.isRegularFile(output.resolve("photo-jp2.jpg")));
        var outputComments = JpegMarkers.source(output.resolve("photo-jp2.jpg")).segments().stream()
                .filter(segment -> segment.marker() == 0xfe)
                .map(segment -> java.util.HexFormat.of().formatHex(segment.payload())).toList();
        assertEquals(sourceInfo.comments(), outputComments);
        assertEquals("existing original", Files.readString(output.resolve("PHOTO.JPG")));
        assertFalse(Files.exists(output.resolve("photo.jp2")));
        assertTrue(Files.readString(result.report().orElseThrow()).contains("jp2_jpegli_encoded"));

        Path lossless = temporary.resolve("Без потерь");
        var losslessSettings = new CompressionSettings(OptionalInt.empty(), CompressionSettings.VideoQuality.ORIGINAL, true, true, false);
        var copied = new CopyJob(event -> {}, true).start(input, lossless, losslessSettings, new Parallelism(OptionalInt.of(1)), "test");
        assertEquals(0, copied.errors());
        assertEquals(VerifiedCopy.hash(input.resolve("photo.jp2")), VerifiedCopy.hash(lossless.resolve("photo.jp2")));
        assertFalse(Files.exists(lossless.resolve("photo-jp2.jpg")));
    }
}
