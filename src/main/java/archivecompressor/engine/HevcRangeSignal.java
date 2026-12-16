package archivecompressor.engine;

import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.regex.Pattern;

import static java.nio.file.LinkOption.NOFOLLOW_LINKS;
import static java.nio.file.StandardOpenOption.READ;
import static java.nio.file.StandardOpenOption.WRITE;

/** Removes the encoder's default limited-range declaration from an otherwise unspecified hvc1 candidate. */
final class HevcRangeSignal {
    private static final int MAX_MOOV_BYTES = 16 * 1024 * 1024;
    private static final Pattern SPS = Pattern.compile("\\] Sequence Parameter Set[ \\t]*$", Pattern.MULTILINE);
    private static final Pattern PPS = Pattern.compile("\\] Picture Parameter Set[ \\t]*$", Pattern.MULTILINE);
    private static final Pattern TRACE_FIELD = Pattern.compile(
            "\\]\\s+(\\d+)\\s+(video_signal_type_present_flag|rbsp_stop_one_bit)\\s+([01])\\s+=");

    private HevcRangeSignal() {}

    static void preserveUnspecified(Path ffmpeg, Path candidate, Path work) throws IOException {
        Signal signal = inspect(ffmpeg, candidate, work);
        rewriteMovie(candidate, signal);
        if (signal != null && inspect(ffmpeg, candidate, work) != null) {
            throw unsupported();
        }
    }

    private static Signal inspect(Path ffmpeg, Path candidate, Path work) throws IOException {
        var result = ToolProcess.run(ffmpeg, List.of("-hide_banner", "-loglevel", "info", "-nostdin",
                "-i", candidate.toString(), "-map", "0:v:0", "-c:v", "copy", "-bsf:v", "trace_headers",
                "-frames:v", "0", "-f", "null", "-"), work, Duration.ofMinutes(1));
        if (result.exitCode() != 0) {
            throw unsupported();
        }
        var sps = SPS.matcher(result.stderr().text());
        if (!sps.find()) {
            throw unsupported();
        }
        int start = sps.end();
        if (sps.find()) {
            throw unsupported();
        }
        // The bounded log must include the complete SPS. The later encoder SEI can exceed the log limit.
        var pps = PPS.matcher(result.stderr().text());
        if (!pps.find(start)) {
            throw unsupported();
        }
        var fields = TRACE_FIELD.matcher(result.stderr().text()).region(start, pps.start());
        if (!fields.find() || !fields.group(2).equals("video_signal_type_present_flag")) {
            throw unsupported();
        }
        if (fields.group(3).equals("0")) {
            return null;
        }
        int signal = Integer.parseInt(fields.group(1));
        if (!fields.find() || !fields.group(2).equals("rbsp_stop_one_bit") || !fields.group(3).equals("1")) {
            throw unsupported();
        }
        return new Signal(signal, Integer.parseInt(fields.group(1)));
    }

    private static void rewriteMovie(Path candidate, Signal signal) throws IOException {
        try (var file = FileChannel.open(candidate, READ, WRITE, NOFOLLOW_LINKS)) {
            long end = file.size();
            for (long offset = 0; offset < end;) {
                var header = ByteBuffer.allocate(16);
                header.limit(8);
                read(file, header, offset);
                long size = Integer.toUnsignedLong(header.getInt(0));
                int type = header.getInt(4);
                int headerSize = 8;
                if (size == 1) {
                    header.limit(16);
                    read(file, header, offset);
                    headerSize = 16;
                    size = header.getLong(8);
                }
                if (size < headerSize || size > end - offset) {
                    throw unsupported();
                }
                if (type == type("moov")) {
                    // The encoder writes moov last, so media offsets do not change.
                    if (headerSize != 8 || size != end - offset || size > MAX_MOOV_BYTES) {
                        throw unsupported();
                    }
                    var movie = ByteBuffer.allocate((int) size);
                    read(file, movie, offset);
                    byte[] bytes = rewriteConfiguration(movie, signal);
                    if (bytes == null) {
                        return;
                    }
                    var updated = ByteBuffer.wrap(bytes);
                    file.position(offset);
                    while (updated.hasRemaining()) {
                        file.write(updated);
                    }
                    file.truncate(file.position());
                    return;
                }
                offset += size;
            }
        }
        throw unsupported();
    }

    private static byte[] rewriteConfiguration(ByteBuffer movie, Signal signal) throws IOException {
        var chain = new ArrayList<Box>();
        chain.add(new Box(0, movie.capacity()));
        for (Box track : boxes(movie, 8, movie.capacity(), "trak")) {
            Box media = only(movie, track.content(), track.end(), "mdia");
            Box mediaInfo = only(movie, media.content(), media.end(), "minf");
            Box sampleTable = only(movie, mediaInfo.content(), mediaInfo.end(), "stbl");
            Box descriptions = only(movie, sampleTable.content(), sampleTable.end(), "stsd");
            var video = boxes(movie, descriptions.content() + 8, descriptions.end(), "hvc1");
            if (video.isEmpty()) {
                continue;
            }
            if (video.size() != 1 || chain.size() != 1 || movie.getInt(descriptions.content() + 4) != 1) {
                throw unsupported();
            }
            Box entry = video.getFirst();
            if (!boxes(movie, entry.content() + 78, entry.end(), "colr").isEmpty()) {
                // Container-level color declarations can override the information in the SPS.
                throw unsupported();
            }
            Box config = only(movie, entry.content() + 78, entry.end(), "hvcC");
            chain.addAll(List.of(track, media, mediaInfo, sampleTable, descriptions, entry, config));
        }
        if (chain.size() == 1) {
            throw unsupported();
        }
        if (signal == null) {
            return null;
        }
        Box config = chain.getLast();
        // HEVCDecoderConfigurationRecord has a 23-byte header followed by arrays of NAL units.
        if (config.end() - config.content() < 23 || movie.get(config.content()) != 1) {
            throw unsupported();
        }
        int offset = config.content() + 23;
        int arrays = Byte.toUnsignedInt(movie.get(offset - 1));
        int spsLengthAt = -1;
        int spsLength = 0;
        for (int i = 0; i < arrays; i++) {
            if (config.end() - offset < 3) {
                throw unsupported();
            }
            int nalType = movie.get(offset) & 63;
            int count = Short.toUnsignedInt(movie.getShort(offset + 1));
            offset += 3;
            for (int n = 0; n < count; n++) {
                if (config.end() - offset < 2) {
                    throw unsupported();
                }
                int length = Short.toUnsignedInt(movie.getShort(offset));
                if (length < 2 || length > config.end() - offset - 2) {
                    throw unsupported();
                }
                if (nalType == 33) {
                    if (spsLengthAt >= 0) {
                        throw unsupported();
                    }
                    spsLengthAt = offset;
                    spsLength = length;
                }
                offset += length + 2;
            }
        }
        if (spsLengthAt < 0 || offset != config.end()) {
            throw unsupported();
        }
        int spsStart = spsLengthAt + 2;
        byte[] replacement = removeDefaultRange(Arrays.copyOfRange(movie.array(), spsStart, spsStart + spsLength),
                signal.start(), signal.stop());
        int delta = replacement.length - spsLength;
        var updated = ByteBuffer.allocate(movie.capacity() + delta);
        updated.put(movie.array(), 0, spsLengthAt).putShort((short) replacement.length).put(replacement);
        updated.put(movie.array(), spsStart + spsLength, movie.capacity() - spsStart - spsLength);
        for (Box box : chain) {
            updated.putInt(box.start(), box.end() - box.start() + delta);
        }
        return updated.array();
    }

    static byte[] removeDefaultRange(byte[] nal, int signal, int stop) throws IOException {
        if (nal.length < 3 || ((nal[0] >>> 1) & 63) != 33) {
            throw unsupported();
        }
        var decoded = new ByteArrayOutputStream(nal.length);
        decoded.write(nal, 0, 2);
        int zeros = 0;
        for (int i = 2; i < nal.length; i++) {
            int value = Byte.toUnsignedInt(nal[i]);
            if (zeros == 2 && value == 3 && i + 1 < nal.length && Byte.toUnsignedInt(nal[i + 1]) <= 3) {
                zeros = 0;
                continue;
            }
            decoded.write(value);
            zeros = value == 0 ? zeros + 1 : 0;
        }
        byte[] rbsp = decoded.toByteArray();
        if (signal < 16 || stop <= signal + 5 || stop >= rbsp.length * 8
                || rbsp.length * 8 - stop > 8 || bit(rbsp, stop) != 1) {
            throw unsupported();
        }
        int declaration = 0;
        for (int i = signal; i < signal + 6; i++) {
            declaration = (declaration << 1) | bit(rbsp, i);
        }
        // present=1, video_format=5 (unspecified), full_range=0, colour_description_present=0.
        if (declaration != 0b110100) {
            throw unsupported();
        }
        byte[] updated = new byte[(stop - 5) / 8 + 1];
        for (int i = 0; i <= stop; i++) {
            if (i < signal || i > signal + 5) {
                int target = i < signal ? i : i - 5;
                updated[target / 8] |= (byte) (bit(rbsp, i) << (7 - target % 8));
            }
        }
        var escaped = new ByteArrayOutputStream(updated.length);
        escaped.write(updated, 0, 2);
        zeros = 0;
        for (int i = 2; i < updated.length; i++) {
            int value = Byte.toUnsignedInt(updated[i]);
            if (zeros == 2 && value <= 3) {
                escaped.write(3);
                zeros = 0;
            }
            escaped.write(value);
            zeros = value == 0 ? zeros + 1 : 0;
        }
        if (escaped.size() > 0xffff) {
            throw unsupported();
        }
        return escaped.toByteArray();
    }

    private static int bit(byte[] bytes, int position) {
        return (bytes[position / 8] >>> (7 - position % 8)) & 1;
    }

    private static int type(String name) {
        return (name.charAt(0) << 24) | (name.charAt(1) << 16) | (name.charAt(2) << 8) | name.charAt(3);
    }

    private static Box only(ByteBuffer data, int start, int end, String name) throws IOException {
        var matches = boxes(data, start, end, name);
        if (matches.size() != 1) {
            throw unsupported();
        }
        return matches.getFirst();
    }

    private static List<Box> boxes(ByteBuffer data, int start, int end, String name) throws IOException {
        if (start > end) {
            throw unsupported();
        }
        var matches = new ArrayList<Box>();
        int wanted = type(name);
        for (int p = start; p < end;) {
            if (end - p < 8) {
                throw unsupported();
            }
            int size = data.getInt(p);
            if (size < 8 || size > end - p) {
                throw unsupported();
            }
            if (data.getInt(p + 4) == wanted) {
                matches.add(new Box(p, p + size));
            }
            p += size;
        }
        return matches;
    }

    private static void read(FileChannel file, ByteBuffer buffer, long offset) throws IOException {
        while (buffer.hasRemaining()) {
            if (file.read(buffer, offset + buffer.position()) < 0) {
                throw new EOFException("Неполный заголовок MP4.");
            }
        }
    }

    private static IOException unsupported() {
        return new IOException("Не удалось сохранить неопределённый диапазон HEVC.");
    }

    private record Box(int start, int end) {
        int content() {
            return start + 8;
        }
    }

    /** Bit positions in the unescaped SPS, including its NAL header. */
    private record Signal(int start, int stop) {}
}
