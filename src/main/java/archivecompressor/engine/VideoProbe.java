package archivecompressor.engine;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

final class VideoProbe {
    private static final Set<String> VIDEO_CODECS = Set.of("h264", "mpeg4");
    private static final Set<String> PIXEL_FORMATS = Set.of("yuv420p", "yuvj420p");
    private static final Set<String> AUDIO_CODECS = Set.of("aac", "mp3", "ac3", "eac3", "alac");
    private static final Duration TIMEOUT = Duration.ofSeconds(30);

    record Rate(int numerator, int denominator) {}
    record Candidate(int videoTrack, List<Integer> audioTracks, List<Integer> subtitleTracks,
                     int width, int height, Rate rate, Rate timeBase, boolean hasTimecode) {
        List<Integer> mediaTracks() {
            var tracks = new java.util.ArrayList<>(audioTracks);
            tracks.add(videoTrack);
            tracks.addAll(subtitleTracks);
            tracks.sort(Integer::compareTo);
            return tracks;
        }
    }

    private VideoProbe() {}

    static Optional<Candidate> inspect(Path ffprobe, Path input, Path work) throws IOException {
        return supportedName(input) ? classify(readReport(ffprobe, input, work), false) : Optional.empty();
    }

    static boolean supportedName(Path input) {
        String name = input.getFileName().toString().toLowerCase(Locale.ROOT);
        return name.endsWith(".mp4") || name.endsWith(".mov");
    }

    static Map<String, String> readReport(Path ffprobe, Path input, Path work) throws IOException {
        var result = ToolProcess.run(ffprobe, List.of("-v", "error", "-show_streams", "-show_chapters", "-show_format",
                "-of", "flat", input.toString()), work, TIMEOUT);
        if (result.exitCode() != 0 || result.stdout().truncated() || !result.stderr().text().isBlank()) {
            throw new IOException("ffprobe не подтвердил структуру видео.");
        }
        return parse(result.stdout().text());
    }

    static Optional<Candidate> classify(String report) throws IOException {
        return classify(parse(report), false);
    }

    static Optional<Candidate> classify(Map<String, String> fields, boolean hevc) throws IOException {
        var codecs = hevc ? Set.of("hevc") : VIDEO_CODECS;
        String container = fields.getOrDefault("format.format_name", "");
        if (!List.of(container.split(",")).contains("mp4") || fields.keySet().stream().anyMatch(key -> key.startsWith("chapters."))) {
            return Optional.empty();
        }

        int streams = positiveInt(fields.get("format.nb_streams"));
        if (streams > 64) {
            return Optional.empty();
        }
        Candidate video = null;
        var audio = new java.util.ArrayList<Integer>();
        var subtitles = new java.util.ArrayList<Integer>();
        boolean timecode = false;
        for (int i = 0; i < streams; i++) {
            String prefix = "streams.stream." + i + ".";
            String type = fields.getOrDefault(prefix + "codec_type", "");
            String tag = fields.getOrDefault(prefix + "codec_tag_string", "");
            if (!hevc && type.equals("data") && (tag.equals("priv") || tag.equals("tmcd"))) {
                timecode |= tag.equals("tmcd");
                continue;
            }
            if (fields.keySet().stream().anyMatch(key -> key.startsWith(prefix + "side_data_list."))) {
                return Optional.empty();
            }
            int track = nonnegativeInt(fields.get(prefix + "index"));
            if (track != i || !"0".equals(fields.get(prefix + "disposition.attached_pic"))) {
                return Optional.empty();
            }
            String codec = fields.getOrDefault(prefix + "codec_name", "");
            if (type.equals("audio") && AUDIO_CODECS.contains(codec)) {
                audio.add(track);
            } else if (type.equals("subtitle") && codec.equals("mov_text")) {
                subtitles.add(track);
            } else if (type.equals("video") && video == null && codecs.contains(codec)) {
                if (!PIXEL_FORMATS.contains(fields.getOrDefault(prefix + "pix_fmt", ""))
                        || !"progressive".equals(fields.get(prefix + "field_order"))
                        || !isSdr(fields.getOrDefault(prefix + "color_transfer", "unknown"))) {
                    return Optional.empty();
                }
                Rate frameRate = rate(fields.get(prefix + "r_frame_rate"));
                if (frameRate == null || !Objects.equals(frameRate, rate(fields.get(prefix + "avg_frame_rate")))) {
                    return Optional.empty();
                }
                Rate timeBase = rate(fields.get(prefix + "time_base"));
                if (timeBase == null) {
                    return Optional.empty();
                }
                int width = positiveInt(fields.get(prefix + "width"));
                int height = positiveInt(fields.get(prefix + "height"));
                video = new Candidate(track, List.of(), List.of(), width, height, frameRate, timeBase, false);
            } else {
                return Optional.empty();
            }
        }
        return video == null ? Optional.empty() : Optional.of(new Candidate(video.videoTrack(), List.copyOf(audio),
                List.copyOf(subtitles), video.width(), video.height(), video.rate(), video.timeBase(), timecode));
    }

    private static boolean isSdr(String transfer) {
        return switch (transfer) {
            case "bt709", "gamma22", "gamma28", "smpte170m", "smpte240m", "iec61966-2-1", "bt2020-10",
                    "bt2020-12", "unknown", "unspecified" -> true;
            default -> false;
        };
    }

    private static Map<String, String> parse(String report) throws IOException {
        var fields = new HashMap<String, String>();
        for (String line : report.lines().toList()) {
            int boundary = line.indexOf('=');
            if (boundary < 1 || boundary == line.length() - 1) {
                throw new IOException("Неполный вывод ffprobe.");
            }
            String key = line.substring(0, boundary);
            String value = line.substring(boundary + 1);
            if (value.startsWith("\"") && value.endsWith("\"") && value.length() >= 2) {
                value = value.substring(1, value.length() - 1);
            }
            if (fields.putIfAbsent(key, value) != null) {
                throw new IOException("Дублирование поля ffprobe.");
            }
        }
        return fields;
    }

    private static int nonnegativeInt(String raw) throws IOException {
        try {
            int value = Integer.parseInt(raw);
            if (value >= 0) {
                return value;
            }
        } catch (NumberFormatException ignored) {
            // Report the same validation failure for missing and malformed fields.
        }
        throw new IOException("Некорректное числовое поле ffprobe.");
    }

    private static int positiveInt(String raw) throws IOException {
        int value = nonnegativeInt(raw);
        if (value == 0) {
            throw new IOException("Нулевое значение обязательного поля ffprobe.");
        }
        return value;
    }

    private static Rate rate(String text) {
        if (text == null) {
            return null;
        }
        String[] parts = text.split("/", -1);
        if (parts.length != 2) {
            return null;
        }
        try {
            int a = positiveInt(parts[0]);
            int b = positiveInt(parts[1]);
            int gcd = java.math.BigInteger.valueOf(a).gcd(java.math.BigInteger.valueOf(b)).intValueExact();
            return new Rate(a / gcd, b / gcd);
        } catch (IOException ex) {
            return null;
        }
    }
}
