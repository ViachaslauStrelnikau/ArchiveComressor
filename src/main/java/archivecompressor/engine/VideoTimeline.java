package archivecompressor.engine;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.List;
import java.util.HexFormat;
import java.util.Optional;
import java.util.regex.Pattern;

final class VideoTimeline {
    private static final Pattern FRAME = Pattern.compile("best_effort_timestamp=(-?[0-9]+)\\|interlaced_frame=0\\|?");
    private static final int MAX_FRAMES = 1_000_000;

    record Measured(int frames, long firstTimestamp, long lastTimestamp, String timestampsSha256) {}

    private VideoTimeline() {}

    static Optional<Measured> inspect(Path ffprobe, Path input, Path work, VideoProbe.Candidate stream, int cpu) throws IOException {
        Path timestamps = Files.createTempFile(work, "frame-times-", ".txt");
        try {
            var result = ToolProcess.run(ffprobe, List.of("-v", "error", "-threads", Integer.toString(cpu), "-select_streams", Integer.toString(stream.videoTrack()),
                    "-show_frames", "-show_entries", "frame=best_effort_timestamp,interlaced_frame:frame_side_data=",
                    "-of", "compact=p=0:nk=0", "-o", timestamps.toString(), input.toString()), work, Duration.ofHours(2));
            if (result.exitCode() != 0 || !result.stderr().text().isBlank()) {
                throw new IOException("ffprobe не подтвердил временную шкалу видео.");
            }
            return read(timestamps, stream.rate(), stream.timeBase());
        } finally {
            Files.deleteIfExists(timestamps);
        }
    }

    static Optional<Measured> read(Path timestamps, VideoProbe.Rate frameRate, VideoProbe.Rate timeBase) throws IOException {
        long periodNumerator = (long) frameRate.denominator() * timeBase.denominator();
        long periodDenominator = (long) frameRate.numerator() * timeBase.numerator();
        if (periodDenominator <= 0 || periodNumerator < periodDenominator) {
            return Optional.empty();
        }
        try (var reader = Files.newBufferedReader(timestamps, StandardCharsets.US_ASCII)) {
            var digest = sha256();
            var encoded = ByteBuffer.allocate(Long.BYTES);
            int count = 0;
            long first = 0;
            long last = 0;
            for (String line; (line = reader.readLine()) != null; ) {
                if (Thread.currentThread().isInterrupted()) {
                    throw new InterruptedIOException("Video timeline verification interrupted");
                }
                var match = FRAME.matcher(line);
                if (count >= MAX_FRAMES || !match.matches()) {
                    return Optional.empty();
                }
                long timestamp = Long.parseLong(match.group(1));
                if (count == 0) {
                    first = timestamp;
                } else {
                    long expected = Math.multiplyExact(count, periodNumerator);
                    long shift = Math.subtractExact(timestamp, first);
                    if (timestamp <= last || shift < expected / periodDenominator
                            || shift > Math.ceilDiv(expected, periodDenominator)) {
                        return Optional.empty();
                    }
                }
                last = timestamp;
                encoded.putLong(0, timestamp);
                digest.update(encoded.array());
                count++;
            }
            return count == 0 ? Optional.empty()
                    : Optional.of(new Measured(count, first, last, HexFormat.of().formatHex(digest.digest())));
        } catch (NumberFormatException | ArithmeticException ex) {
            return Optional.empty();
        }
    }

    private static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 unavailable", ex);
        }
    }
}
