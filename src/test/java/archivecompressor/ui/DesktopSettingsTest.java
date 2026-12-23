package archivecompressor.ui;

import archivecompressor.engine.ArchivePaths;
import archivecompressor.engine.ArchivePlan;
import archivecompressor.engine.CompressionSettings;
import archivecompressor.engine.Parallelism;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.util.List;
import java.util.OptionalInt;
import java.util.UUID;
import java.util.prefs.BackingStoreException;
import java.util.prefs.Preferences;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DesktopSettingsTest {
    @Test
    void documentCompressionDefaultsToOffAndKeepsSavedOptIn() throws BackingStoreException {
        var preferences = Preferences.userRoot().node("archivecompressor-test-" + UUID.randomUUID());
        try {
            assertFalse(DesktopSettings.load(preferences).compression().compressDocuments());

            preferences.putBoolean("compressDocuments", true);
            assertTrue(DesktopSettings.load(preferences).compression().compressDocuments());
        } finally {
            preferences.removeNode();
        }
    }

    @Test
    void enablesFastVideoByDefaultAndKeepsSavedOptOut() throws BackingStoreException {
        var preferences = Preferences.userRoot().node("archivecompressor-test-" + UUID.randomUUID());
        try {
            assertEquals(CompressionSettings.VideoQuality.FAST, DesktopSettings.load(preferences).compression().videoQuality());
            preferences.put("video", "HIGH");
            assertEquals(CompressionSettings.VideoQuality.FAST, DesktopSettings.load(preferences).compression().videoQuality());
            preferences.putBoolean("fastVideo", false);
            assertEquals(CompressionSettings.VideoQuality.HIGH, DesktopSettings.load(preferences).compression().videoQuality());
        } finally {
            preferences.removeNode();
        }
    }

    @Test
    void defaultsAndPlanValidityFollowPathsProfilesAndParallelism() {
        var defaults = DesktopSettings.DEFAULT;
        assertEquals(80, defaults.compression().jpegQuality().orElseThrow());
        assertEquals(CompressionSettings.VideoQuality.FAST, defaults.compression().videoQuality());
        assertEquals(Parallelism.AUTO, defaults.jobs());
        var settings = new DesktopSettings("Исходник", "Результат", defaults.compression(), defaults.jobs());
        var archive = new ArchivePlan(new ArchivePaths(Path.of(settings.input()), Path.of(settings.output())),
                List.of(), List.of(), List.of(), 0, 100, 0);
        var prepared = new DesktopSettings.Prepared(settings, archive);

        assertTrue(prepared.matches(settings));
        assertFalse(prepared.matches(new DesktopSettings(settings.input(), "Другой результат", settings.compression(), settings.jobs())));
        assertFalse(prepared.matches(new DesktopSettings(settings.input(), settings.output(),
                new CompressionSettings(OptionalInt.empty(), defaults.compression().videoQuality()), settings.jobs())));
        assertFalse(prepared.matches(new DesktopSettings(settings.input(), settings.output(), settings.compression(),
                DesktopSettings.parallelism("1"))));
        assertThrows(IllegalArgumentException.class, () -> DesktopSettings.parallelism("0"));
    }

    @Test
    void progressUsesCompletedSourceBytesAndStaysWithinBounds() {
        assertEquals(70, DesktopSettings.progress(70, 100));
        assertEquals(100, DesktopSettings.progress(Long.MAX_VALUE, Long.MAX_VALUE));
        assertEquals(0, DesktopSettings.progress(1, 0));
    }

    @Test
    void estimatesTimeOnlyAfterTheRateCanBeMeasured() {
        assertTrue(DesktopSettings.estimateSeconds(40_000, 20_000, 1_000_000_000).isEmpty());
        assertTrue(DesktopSettings.estimateSeconds(40_000, 0, 3_000_000_000L).isEmpty());
        assertEquals(6, DesktopSettings.estimateSeconds(40_000, 20_000, 3_000_000_000L).orElseThrow());
    }
}
