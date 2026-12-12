package archivecompressor.engine;

import java.io.BufferedInputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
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
                if (segment.marker() == 0xe1 && Arrays.equals(segment.payload(), 0, Math.min(6, segment.payload().length),
                        EXIF, 0, EXIF.length)) {
                    if (exifSeen) {
                        throw invalidExif();
                    }
                    exifSeen = true;
                    orientation = orientation(segment.payload());
                }
            }
            return new Header(header.stream().filter(Segment::metadata).toList(), orientation, color);
        }
    }

    static void restore(Header source, Path encoded, Path candidate) throws IOException {
        try (var input = open(encoded)) {
            var header = readHeader(input);
            List<Segment> sourceAdobe = adobe(source.segments());
            List<Segment> candidateAdobe = adobe(header);
            if (sourceAdobe.size() != candidateAdobe.size() || sourceAdobe.size() > 1
                    || !sourceAdobe.isEmpty() && !Arrays.equals(sourceAdobe.getFirst().payload(), candidateAdobe.getFirst().payload())) {
                throw new IOException("Изменился цветовой маркер JPEG.");
            }
            try (var output = new DataOutputStream(Files.newOutputStream(candidate, CREATE_NEW, WRITE, NOFOLLOW_LINKS))) {
                output.writeShort(0xffd8);
                for (var segment : source.segments()) {
                    write(output, segment);
                }
                for (var segment : header) {
                    if (!segment.metadata()) {
                        write(output, segment);
                    }
                }
                input.transferTo(output);
            }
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

    private static int orientation(byte[] exif) throws IOException {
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
        int orientation = 0;
        for (int i = 0; i < entries; i++) {
            int entry = offset + 2 + i * 12;
            if (tiff.getShort(entry) == 0x112) {
                int value = Short.toUnsignedInt(tiff.getShort(entry + 8));
                if (orientation != 0 || tiff.getShort(entry + 2) != 3 || tiff.getInt(entry + 4) != 1
                        || value < 1 || value > 8) {
                    throw invalidExif();
                }
                orientation = value;
            }
        }
        return orientation == 0 ? 1 : orientation;
    }

    private static IOException invalidExif() {
        return new IOException("Невозможно подтвердить ориентацию EXIF.");
    }
}
