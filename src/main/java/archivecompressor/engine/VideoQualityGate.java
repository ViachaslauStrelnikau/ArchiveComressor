package archivecompressor.engine;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;

final class VideoQualityGate {
    static final String VMAF_MODEL = "vmaf_v0.6.1";
    static final double MIN_VMAF = 80;
    private static final int MAX_FRAMES = 1_000_000;

    record Scores(double mean, double percentile05) {}

    private VideoQualityGate() {}

    static boolean passes(long sourceBytes, long resultBytes, Scores scores) {
        return passes(sourceBytes, resultBytes, scores, MIN_VMAF);
    }

    static boolean passes(long sourceBytes, long resultBytes, Scores scores, double minimum) {
        return savesEnough(sourceBytes, resultBytes) && passesVmaf(scores, minimum);
    }

    static boolean savesEnough(long sourceBytes, long resultBytes) {
        // floor(source * 0.85), computed without multiplying the full source size.
        long maximum = sourceBytes / 100 * 85 + sourceBytes % 100 * 85 / 100;
        return sourceBytes > 0 && resultBytes > 0 && resultBytes <= maximum;
    }

    static boolean passesVmaf(Scores scores, double minimum) {
        return valid(scores.mean()) && valid(scores.percentile05())
                && scores.mean() >= minimum && scores.percentile05() >= minimum;
    }

    static Scores read(Path log, int frames) throws IOException {
        if (frames < 1 || frames > MAX_FRAMES) {
            throw invalid();
        }
        try (var reader = Files.newBufferedReader(log, StandardCharsets.UTF_8)) {
            String header = reader.readLine();
            if (header == null) {
                throw invalid();
            }
            List<String> columns = Arrays.asList(header.split(",", -1));
            int position = columns.indexOf("vmaf");
            if (!columns.getFirst().equals("Frame") || position < 1 || columns.lastIndexOf("vmaf") != position) {
                throw invalid();
            }
            double[] values = new double[frames];
            double total = 0;
            for (int i = 0; i < frames; i++) {
                if (Thread.currentThread().isInterrupted()) {
                    throw new InterruptedIOException("VMAF verification interrupted");
                }
                String row = reader.readLine();
                if (row == null) {
                    throw invalid();
                }
                String[] fields = row.split(",", -1);
                if (fields.length != columns.size() || !fields[0].equals(Integer.toString(i))) {
                    throw invalid();
                }
                values[i] = Double.parseDouble(fields[position]);
                if (!valid(values[i])) {
                    throw invalid();
                }
                total += values[i];
            }
            if (reader.readLine() != null) {
                throw invalid();
            }
            Arrays.sort(values);
            return new Scores(total / frames, values[Math.ceilDiv(frames, 20) - 1]);
        } catch (NumberFormatException ex) {
            throw invalid();
        }
    }

    private static boolean valid(double score) {
        return Double.isFinite(score) && score >= 0 && score <= 100;
    }

    private static IOException invalid() {
        return new IOException("Отчёт VMAF не подтверждает оценку каждого кадра.");
    }
}
