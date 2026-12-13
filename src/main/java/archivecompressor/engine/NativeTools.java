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
        OXIPNG("oxipng", "oxipng.exe", List.of("--version"), "oxipng");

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
            var result = ToolProcess.run(root.resolve(tool.executable), tool.probe, root, Duration.ofSeconds(5));
            String output = result.stdout().text() + "\n" + result.stderr().text();
            if (result.exitCode() == 0 && (tool != Tool.SEVEN_ZIP || supportsZip(output))) {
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

    private static boolean supportsZip(String output) {
        String description = output.toLowerCase(Locale.ROOT);
        return description.lines().anyMatch(line -> line.matches(".*\\szip\\s+zip(\\s.*)?"))
                && description.lines().anyMatch(line -> line.matches(".*\\sdeflate\\s*"));
    }
}
