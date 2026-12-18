package archivecompressor.engine;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

final class NativeTools {
    private NativeTools() {}
    static final String UNAVAILABLE = "unavailable";
    enum Tool {
        SEVEN_ZIP("7z", "7z.exe", List.of("i"), "7-zip"),
        JPEGTRAN("jpegtran", "jpegtran.exe", List.of("-version"), "libjpeg"),
        OXIPNG("oxipng", "oxipng.exe", List.of("--version"), "oxipng"),
        CJPEGLI("cjpegli", "cjpegli.exe", List.of(), "Jpegli 0.11.2"),
        SSIMULACRA2("ssimulacra2", "ssimulacra2.exe", List.of(), "SSIMULACRA2 0.13.0"),
        FFMPEG("ffmpeg", "ffmpeg.exe", List.of("-version"), "ffmpeg version"),
        FFPROBE("ffprobe", "ffprobe.exe", List.of("-version"), "ffprobe version");

        final String key;
        final String executable;
        final List<String> probe;
        final String marker;

        Tool(String key, String executable, List<String> probe, String marker) {
            this.key = key;
            this.executable = executable;
            this.probe = probe;
            this.marker = marker;
        }
    }

    static Path configuredDirectory() {
        String configured = System.getenv("ARCHIVE_COMPRESS_TOOLS");
        if (configured == null || configured.isBlank()) {
            configured = System.getProperty("archivecompress.tools", "tools");
        }
        return Path.of(configured).toAbsolutePath().normalize();
    }

    static Map<String, String> inspect(Path directory) throws InterruptedIOException {
        Path root = directory.toAbsolutePath().normalize();
        var versions = new LinkedHashMap<String, String>();
        for (Tool tool : Tool.values()) {
            versions.put(tool.key, probe(root, tool));
        }
        return Map.copyOf(versions);
    }

    static String probe(Path root, Tool tool) throws InterruptedIOException {
        try {
            if (tool == Tool.CJPEGLI || tool == Tool.SSIMULACRA2) {
                return JpegCalibration.matches(root.resolve(tool.executable), tool == Tool.CJPEGLI) ? tool.marker : UNAVAILABLE;
            }
            var result = ToolProcess.run(root.resolve(tool.executable), tool.probe, root, Duration.ofSeconds(5));
            String output = result.stdout().text() + "\n" + result.stderr().text();
            if (result.exitCode() == 0 && (tool != Tool.SEVEN_ZIP || supportsZip(output))) {
                if (tool == Tool.FFMPEG && (!output.contains("--enable-libx265") || !output.contains("--enable-libvmaf"))) {
                    return UNAVAILABLE;
                }
                return output.lines().map(String::strip)
                        .filter(line -> line.toLowerCase(Locale.ROOT).startsWith(tool.marker))
                        .findFirst().orElse(UNAVAILABLE);
            }
        } catch (InterruptedIOException ex) {
            throw ex;
        } catch (IOException ex) {
            return UNAVAILABLE;
        }
        return UNAVAILABLE;
    }

    static boolean videoAvailable(Map<String, String> versions) {
        return hasVersion(versions, Tool.FFMPEG) && hasVersion(versions, Tool.FFPROBE);
    }

    static boolean jpeg2000Available(Map<String, String> versions) throws InterruptedIOException {
        if (!videoAvailable(versions) || !Tool.CJPEGLI.marker.equals(versions.get(Tool.CJPEGLI.key))
                || !Tool.SSIMULACRA2.marker.equals(versions.get(Tool.SSIMULACRA2.key))) return false;
        Path directory = configuredDirectory();
        try {
            return versions.get(Tool.FFMPEG.key).equals(probe(directory, Tool.FFMPEG))
                    && JpegCalibration.matches(directory.resolve(Tool.CJPEGLI.executable), true)
                    && JpegCalibration.matches(directory.resolve(Tool.SSIMULACRA2.executable), false);
        } catch (InterruptedIOException ex) {
            throw ex;
        } catch (IOException ex) {
            return false;
        }
    }

    private static boolean hasVersion(Map<String, String> versions, Tool tool) {
        return versions.getOrDefault(tool.key, UNAVAILABLE).toLowerCase(Locale.ROOT).startsWith(tool.marker);
    }

    static JpegCalibration jpegProfile(Map<String, String> versions) throws InterruptedIOException {
        if (!Tool.CJPEGLI.marker.equals(versions.get(Tool.CJPEGLI.key))) {
            return null;
        }
        Path directory = configuredDirectory();
        try {
            return JpegCalibration.open(directory.resolve(Tool.CJPEGLI.executable), directory.resolve(Tool.SSIMULACRA2.executable));
        } catch (InterruptedIOException ex) {
            throw ex;
        } catch (IOException ex) {
            return null;
        }
    }

    private static boolean supportsZip(String output) {
        String description = output.toLowerCase(Locale.ROOT);
        return description.lines().anyMatch(line -> line.matches(".*\\szip\\s+zip(\\s.*)?"))
                && description.lines().anyMatch(line -> line.matches(".*\\sdeflate\\s*"));
    }
}
