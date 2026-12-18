package archivecompressor.engine;

import java.io.BufferedInputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static java.nio.file.LinkOption.NOFOLLOW_LINKS;
import static java.nio.file.StandardOpenOption.CREATE_NEW;
import static java.nio.file.StandardOpenOption.WRITE;

final class JpegMarkers {
    private static final int MAX_HEADER_BYTES = 16 * 1024 * 1024;
    private static final byte[] EXIF = {'E', 'x', 'i', 'f', 0, 0};

    record Segment(int marker, byte[] payload) {
        boolean metadata() {
            return (marker >= 0xe0 && marker <= 0xef) || marker == 0xfe;
        }
    }

    record Header(List<Segment> segments, int orientation, boolean color) {}

    private JpegMarkers() {}

    static Header source(Path input) throws IOException {
        try (var stream = open(input)) {
            var header = readHeader(stream);
            int orientation = 1;
            boolean exifSeen = false;
            boolean color = false;
            for (var segment : header) {
                if (segment.marker() == 0xc0 || segment.marker() == 0xc1 || segment.marker() == 0xc2) {
                    color = segment.payload().length >= 6 && segment.payload()[5] == 3;
                }
                if (segment.marker() == 0xe1 && isExif(segment.payload())) {
                    if (exifSeen) {
                        throw invalidExif();
                    }
                    exifSeen = true;
                    orientation = orientation(segment.payload());
                }
            }
            return new Header(header.stream().filter(Segment::metadata)
                    .filter(segment -> !isMpf(segment)).toList(), orientation, color);
        }
    }

    private static boolean isMpf(Segment segment) {
        byte[] data = segment.payload();
        return segment.marker() == 0xe2 && data.length >= 4
                && data[0] == 'M' && data[1] == 'P' && data[2] == 'F' && data[3] == 0;
    }

    static boolean restore(Header source, Path encoded, Path candidate) throws IOException {
        try (var input = open(encoded)) {
            var header = readHeader(input);
            List<Segment> sourceAdobe = adobe(source.segments());
            List<Segment> candidateAdobe = adobe(header);
            boolean sameAdobe = sourceAdobe.size() == candidateAdobe.size() && sourceAdobe.size() <= 1
                    && (sourceAdobe.isEmpty() || Arrays.equals(sourceAdobe.getFirst().payload(), candidateAdobe.getFirst().payload()));
            boolean compatibleAdobe = !sameAdobe && compatibleYcbcrAdobe(source, header, sourceAdobe, candidateAdobe);
            if (!sameAdobe && !compatibleAdobe) {
                throw new IOException("Изменился цветовой маркер JPEG.");
            }
            if (!compatibleAdobe) {
                writeRestored(source.segments(), header, input, candidate);
                return false;
            }
            // The old encoder flags describe the old bitstream, not the new one.
            var metadata = new ArrayList<Segment>();
            for (var segment : source.segments()) {
                if (segment.marker() == 0xee) {
                    byte[] data = segment.payload().clone();
                    data[7] = 0;
                    data[8] = 0;
                    metadata.add(new Segment(segment.marker(), data));
                } else metadata.add(segment);
            }
            Path reference = Files.createTempFile(candidate.getParent(), "jpeg-color-reference-", ".jpg");
            boolean candidateCreated = false;
            try {
                Files.delete(reference);
                try (var referenceInput = open(encoded)) {
                    var referenceHeader = readHeader(referenceInput);
                    writeRestored(metadata.stream().filter(s -> s.marker() != 0xee).toList(), referenceHeader, referenceInput, reference);
                }
                writeRestored(metadata, header, input, candidate);
                candidateCreated = true;
                verifyColorEquivalent(reference, candidate);
            } catch (IOException | RuntimeException ex) {
                if (candidateCreated) Files.deleteIfExists(candidate);
                throw ex;
            } finally {
                Files.deleteIfExists(reference);
            }
            return true;
        }
    }

    private static boolean compatibleYcbcrAdobe(Header source, List<Segment> candidate, List<Segment> sourceAdobe,
                                                  List<Segment> candidateAdobe) {
        if (!source.color() || sourceAdobe.size() != 1 || !candidateAdobe.isEmpty()) return false;
        byte[] adobe = sourceAdobe.getFirst().payload();
        if (adobe.length != 12 || !Arrays.equals(Arrays.copyOf(adobe, 5), new byte[]{'A', 'd', 'o', 'b', 'e'})
                || adobe[5] != 0 || adobe[6] != 100 || adobe[8] != 0 || adobe[9] != 0 || adobe[10] != 0
                || adobe[11] != 1 || adobe[7] != 0 && adobe[7] != 0x40) return false;
        boolean jfif = source.segments().stream().anyMatch(s -> s.marker() == 0xe0 && s.payload().length >= 5
                && Arrays.equals(Arrays.copyOf(s.payload(), 5), new byte[]{'J', 'F', 'I', 'F', 0}));
        long frames = candidate.stream().filter(s -> s.marker() == 0xc0 || s.marker() == 0xc1 || s.marker() == 0xc2).count();
        return jfif && frames == 1 && candidate.stream().anyMatch(s -> {
            byte[] data = s.payload();
            return (s.marker() == 0xc0 || s.marker() == 0xc1 || s.marker() == 0xc2)
                    && data.length >= 15 && data[0] == 8 && data[5] == 3
                    && data[6] == 1 && data[9] == 2 && data[12] == 3;
        });
    }

    private static void writeRestored(List<Segment> metadata, List<Segment> encodedHeader,
                                      DataInputStream input, Path outputPath) throws IOException {
        boolean created = false;
        try (var output = new DataOutputStream(Files.newOutputStream(outputPath, CREATE_NEW, WRITE, NOFOLLOW_LINKS))) {
            created = true;
            output.writeShort(0xffd8);
            for (var segment : metadata) write(output, segment);
            for (var segment : encodedHeader) if (!segment.metadata()) write(output, segment);
            input.transferTo(output);
        } catch (IOException | RuntimeException ex) {
            if (created) {
                try { Files.deleteIfExists(outputPath); }
                catch (IOException cleanup) { ex.addSuppressed(cleanup); }
            }
            throw ex;
        }
    }

    private static void verifyColorEquivalent(Path reference, Path candidate) throws IOException {
        var first = LosslessImage.decode(reference, true);
        var second = LosslessImage.decode(candidate, true);
        int width = first.getWidth(), height = first.getHeight();
        if (width != second.getWidth() || height != second.getHeight()) throw new IOException("Изменился размер JPEG.");
        int[] a = new int[width], b = new int[width];
        for (int y = 0; y < height; y++) {
            if (Thread.currentThread().isInterrupted()) throw new java.io.InterruptedIOException("JPEG color check interrupted");
            first.getRGB(0, y, width, 1, a, 0, width);
            second.getRGB(0, y, width, 1, b, 0, width);
            if (!Arrays.equals(a, b)) throw new IOException("Изменились цвета JPEG.");
        }
    }

    private static List<Segment> adobe(List<Segment> segments) {
        return segments.stream().filter(segment -> segment.marker() == 0xee).toList();
    }

    private static List<Segment> readHeader(DataInputStream input) throws IOException {
        if (input.readUnsignedShort() != 0xffd8) {
            throw new IOException("Неверная сигнатура JPEG.");
        }
        var result = new ArrayList<Segment>();
        int bytes = 2;
        while (bytes < MAX_HEADER_BYTES) {
            if (input.readUnsignedByte() != 0xff) {
                throw new IOException("Повреждён заголовок JPEG.");
            }
            int marker;
            do {
                marker = input.readUnsignedByte();
                bytes++;
            } while (marker == 0xff && bytes < MAX_HEADER_BYTES);
            int length = input.readUnsignedShort() - 2;
            if (marker < 0xc0 || marker >= 0xd0 && marker <= 0xd9 || length < 0) {
                throw new IOException("Повреждён сегмент JPEG.");
            }
            bytes += length + 4;
            byte[] data = new byte[length];
            input.readFully(data);
            result.add(new Segment(marker, data));
            if (marker == 0xda) {
                return result;
            }
        }
        throw new IOException("Заголовок JPEG превышает допустимый размер.");
    }

    private static void write(DataOutputStream output, Segment segment) throws IOException {
        output.writeShort(0xff00 | segment.marker());
        output.writeShort(segment.payload().length + 2);
        output.write(segment.payload());
    }

    private static DataInputStream open(Path path) throws IOException {
        return new DataInputStream(new BufferedInputStream(Files.newInputStream(path, NOFOLLOW_LINKS)));
    }

    static boolean isExif(byte[] data) {
        return data.length >= EXIF.length && Arrays.equals(data, 0, EXIF.length, EXIF, 0, EXIF.length);
    }

    static boolean isSamsungNv8(byte[] exif) throws IOException {
        if (exif == null) {
            return false;
        }
        var tiff = exifDirectory(exif);
        int entries = Short.toUnsignedInt(tiff.getShort());
        boolean make = false;
        boolean model = false;
        for (int i = 0; i < entries; i++) {
            int entry = tiff.position() + i * 12;
            switch (tiff.getShort(entry)) {
                case 0x010f -> make = matchesAsciiTag(tiff, entry, "SAMSUNG TECHWIN");
                case 0x0110 -> model = matchesAsciiTag(tiff, entry, "NV8 , VLUU NV8");
                default -> { }
            }
        }
        return make && model;
    }

    private static boolean matchesAsciiTag(ByteBuffer tiff, int entry, String expected) {
        int length = tiff.getInt(entry + 4);
        int offset = tiff.getInt(entry + 8);
        if (tiff.getShort(entry + 2) != 2 || length <= expected.length()
                || offset < 8 || offset > tiff.capacity() - length || tiff.get(offset + length - 1) != 0) {
            return false;
        }
        var data = new String(tiff.array(), tiff.arrayOffset() + offset, length - 1, StandardCharsets.US_ASCII);
        return data.stripTrailing().equals(expected);
    }

    private static ByteBuffer exifDirectory(byte[] exif) throws IOException {
        var tiff = ByteBuffer.wrap(exif, EXIF.length, exif.length - EXIF.length).slice();
        if (tiff.capacity() < 8) {
            throw invalidExif();
        }
        tiff.order(switch (tiff.getShort(0)) {
            case 0x4949 -> ByteOrder.LITTLE_ENDIAN;
            case 0x4d4d -> ByteOrder.BIG_ENDIAN;
            default -> throw invalidExif();
        });
        int offset = tiff.getInt(4);
        if (tiff.getShort(2) != 42 || offset < 8 || offset > tiff.capacity() - 2) {
            throw invalidExif();
        }
        int entries = Short.toUnsignedInt(tiff.getShort(offset));
        if (tiff.capacity() - offset - 2 < entries * 12) {
            throw invalidExif();
        }
        return tiff.position(offset);
    }

    private static int orientation(byte[] exif) throws IOException {
        var tiff = exifDirectory(exif);
        int entries = Short.toUnsignedInt(tiff.getShort());
        int orientation = 0;
        boolean found = false;
        for (int i = 0; i < entries; i++) {
            int entry = tiff.position() + i * 12;
            if (tiff.getShort(entry) == 0x112) {
                int value = Short.toUnsignedInt(tiff.getShort(entry + 8));
                if (found || tiff.getShort(entry + 2) != 3 || tiff.getInt(entry + 4) != 1
                        || value > 8) {
                    throw invalidExif();
                }
                found = true;
                orientation = value;
            }
        }
        return orientation == 0 ? 1 : orientation;
    }

    private static IOException invalidExif() {
        return new IOException("Невозможно подтвердить ориентацию EXIF.");
    }
}
