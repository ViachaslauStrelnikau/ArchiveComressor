package archivecompressor.ui;

import archivecompressor.engine.ArchivePlan;
import archivecompressor.engine.CompressionSettings;
import archivecompressor.engine.JobJournal;
import archivecompressor.engine.Parallelism;

import java.nio.file.Path;
import java.util.OptionalInt;
import java.util.OptionalLong;
import java.util.prefs.Preferences;

record DesktopSettings(String input, String output, CompressionSettings compression, Parallelism jobs) {
    static final DesktopSettings DEFAULT = new DesktopSettings("", "",
            new CompressionSettings(OptionalInt.of(80), CompressionSettings.VideoQuality.FAST, true, true, false),
            Parallelism.AUTO);

    static DesktopSettings load(Preferences preferences) {
        var defaults = DEFAULT.compression();
        try {
            int stored = preferences.getInt("jpeg", defaults.jpegQuality().orElseThrow());
            boolean videoEnabled = CompressionSettings.VideoQuality.valueOf(
                    preferences.get("video", defaults.videoQuality().name())) != CompressionSettings.VideoQuality.ORIGINAL;
            var video = videoEnabled
                    ? (preferences.getBoolean("fastVideo", true) ? CompressionSettings.VideoQuality.FAST
                            : CompressionSettings.VideoQuality.HIGH)
                    : CompressionSettings.VideoQuality.ORIGINAL;
            return new DesktopSettings("", "",
                    new CompressionSettings(stored == 0 ? OptionalInt.empty() : OptionalInt.of(stored),
                            video,
                            preferences.getBoolean("jpegProgressive", defaults.jpegProgressive()),
                            preferences.getBoolean("compressImages", defaults.compressImages()),
                            preferences.getBoolean("compressDocuments", defaults.compressDocuments())),
                    parallelism(preferences.get("jobs", "")));
        } catch (IllegalArgumentException ex) {
            return DEFAULT;
        }
    }

    record Prepared(DesktopSettings settings, ArchivePlan archive) {
        boolean matches(DesktopSettings current) {
            return settings.equals(current);
        }
    }

    static DesktopSettings restore(JobJournal.Snapshot job) {
        return new DesktopSettings(job.input().toString(), job.output().toString(), job.compression(), job.jobs());
    }

    Path inputPath() {
        return path(input);
    }

    Path outputPath() {
        return path(output);
    }

    static Path path(String text) {
        if (text.isBlank()) {
            throw new IllegalArgumentException("Укажите обе папки.");
        }
        return Path.of(text.strip()).toAbsolutePath().normalize();
    }

    static Parallelism parallelism(String text) {
        if (text.isBlank() || text.strip().equalsIgnoreCase("Авто")) {
            return Parallelism.AUTO;
        }
        try {
            return new Parallelism(OptionalInt.of(Integer.parseInt(text.strip())));
        } catch (IllegalArgumentException ex) {
            throw new IllegalArgumentException("Укажите число заданий больше нуля или «Авто».", ex);
        }
    }

    static int progress(long done, long total) {
        if (total <= 0) {
            return 0;
        }
        return (int) Math.min(100, Math.max(0, done * 100.0 / total));
    }

    static OptionalLong estimateSeconds(long remainingBytes, long sampledBytes, long elapsedNanos) {
        if (sampledBytes <= 0 || elapsedNanos < 3_000_000_000L || remainingBytes <= 0) {
            return OptionalLong.empty();
        }
        double seconds = remainingBytes / (double) sampledBytes * (elapsedNanos / 1_000_000_000.0);
        return seconds >= Long.MAX_VALUE / 1_000_000_000L ? OptionalLong.empty() : OptionalLong.of((long) Math.ceil(seconds));
    }
}
