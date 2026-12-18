package archivecompressor.engine;

import java.io.EOFException;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static java.nio.file.LinkOption.NOFOLLOW_LINKS;
import static java.nio.file.StandardOpenOption.READ;

/** Conservative subset: three 8-bit sRGB components and no known metadata requiring conversion. */
final class Jpeg2000Info {
    private static final byte[] ACCEPTED_UUID = java.util.HexFormat.of().parseHex("617000deec87d511b2ed00500471fddc");
    private static final byte[] SRGB = {1, 0, 0, 0, 0, 0, 16};
    record Image(int width, int height, boolean discardedUnknownMetadata, List<String> comments) {
        Image { comments = List.copyOf(comments); }
        long pixels() { return (long) width * height; }
    }
    private record Box(String type, long body, long end) {}

    private Jpeg2000Info() {}

    static long reservationBytes(Image image, long sourceBytes) {
        return Math.addExact(Math.multiplyExact(image.pixels(), 9), Math.multiplyExact(sourceBytes, 3));
    }

    static Image inspect(Path path) throws IOException {
        try (var file = FileChannel.open(path, READ, NOFOLLOW_LINKS)) {
            long end = file.size(), position = 0;
            boolean signature = false, type = false, codestream = false, discarded = false;
            var comments = new ArrayList<String>();
            Image image = null;
            int count = 0;
            while (position < end) {
                if (++count > 4096) throw unsupported(path);
                Box box = box(file, position, end, path);
                switch (box.type()) {
                    case "jP  " -> {
                        if (position != 0 || signature || box.end() - box.body() != 4
                                || !Arrays.equals(read(file, box.body(), 4), new byte[]{13, 10, (byte) 0x87, 10})) throw unsupported(path);
                        signature = true;
                    }
                    case "ftyp" -> {
                        if (!signature || type || box.end() - box.body() < 8
                                || !Arrays.equals(read(file, box.body(), 4), new byte[]{'j','p','2',' '})) throw unsupported(path);
                        type = true;
                    }
                    case "uuid" -> {
                        if (!type || box.end() - box.body() < 16
                                || !Arrays.equals(read(file, box.body(), 16), ACCEPTED_UUID)) throw unsupported(path);
                        discarded = true;
                    }
                    case "jp2h" -> {
                        if (!type || image != null) throw unsupported(path);
                        image = header(file, box, path);
                    }
                    case "jp2c" -> {
                        if (image == null || codestream || box.end() == box.body()) throw unsupported(path);
                        discarded |= readCodestream(file, box, path, comments);
                        codestream = true;
                    }
                    default -> throw unsupported(path);
                }
                position = box.end();
            }
            if (!signature || !type || image == null || !codestream) throw unsupported(path);
            return new Image(image.width(), image.height(), discarded, comments);
        }
    }

    private static Image header(FileChannel file, Box header, Path path) throws IOException {
        long position = header.body();
        int width = 0, height = 0;
        boolean color = false;
        int count = 0;
        while (position < header.end()) {
            if (++count > 32) throw unsupported(path);
            Box box = box(file, position, header.end(), path);
            if (box.type().equals("ihdr")) {
                if (width != 0 || box.end() - box.body() != 14) throw unsupported(path);
                ByteBuffer data = ByteBuffer.wrap(read(file, box.body(), 14));
                height = data.getInt(); width = data.getInt();
                int components = Short.toUnsignedInt(data.getShort());
                int bits = Byte.toUnsignedInt(data.get()), compression = Byte.toUnsignedInt(data.get());
                int unknownColor = Byte.toUnsignedInt(data.get()), intellectualProperty = Byte.toUnsignedInt(data.get());
                if (unknownColor != 0) throw new VerifiedCopy.CopyFailure("jp2_unknown_color", path);
                if (width <= 0 || height <= 0 || width > 100_000 || (long) width * height > 40_000_000
                        || components != 3 || bits != 7 || compression != 7 || intellectualProperty != 0)
                    throw unsupported(path);
            } else if (box.type().equals("colr")) {
                if (color || box.end() - box.body() != SRGB.length || !Arrays.equals(read(file, box.body(), SRGB.length), SRGB))
                    throw unsupported(path);
                color = true;
            } else throw unsupported(path);
            position = box.end();
        }
        if (width == 0 || !color) throw unsupported(path);
        return new Image(width, height, false, List.of());
    }

    private static boolean readCodestream(FileChannel file, Box stream, Path path, List<String> comments) throws IOException {
        long position = stream.body(), end = stream.end();
        if (end - position < 4 || !Arrays.equals(read(file, position, 2), new byte[]{(byte) 0xff, 0x4f})) throw unsupported(path);
        position += 2;
        boolean tileSeen = false, discarded = false;
        int markers = 0;
        while (position < end) {
            if (++markers > 100_000 || end - position < 2) throw unsupported(path);
            byte[] marker = read(file, position, 2);
            if (Byte.toUnsignedInt(marker[0]) != 0xff) throw unsupported(path);
            int kind = Byte.toUnsignedInt(marker[1]);
            if (kind == 0xd9) {
                if (!tileSeen || position + 2 != end) throw unsupported(path);
                return discarded;
            }
            if (kind == 0x90) {
                if (end - position < 12) throw unsupported(path);
                byte[] sot = read(file, position + 2, 10);
                if (Byte.toUnsignedInt(sot[0]) * 256 + Byte.toUnsignedInt(sot[1]) != 10) throw unsupported(path);
                long tileBytes = Integer.toUnsignedLong(ByteBuffer.wrap(sot, 4, 4).getInt());
                long tileEnd = tileBytes == 0 ? end - 2 : position + tileBytes;
                if (tileEnd > end - 2 || tileEnd < position + 14) throw unsupported(path);
                position += 12;
                while (true) {
                    if (++markers > 100_000 || tileEnd - position < 2) throw unsupported(path);
                    byte[] tileMarker = read(file, position, 2);
                    if (Byte.toUnsignedInt(tileMarker[0]) != 0xff) throw unsupported(path);
                    int tileKind = Byte.toUnsignedInt(tileMarker[1]);
                    if (tileKind == 0x93) { position = tileEnd; tileSeen = true; break; }
                    long next = segmentEnd(file, position, tileEnd, path);
                    if (tileKind == 0x64) discarded |= comment(file, position, next, path, comments);
                    position = next;
                }
            } else {
                long next = segmentEnd(file, position, end, path);
                if (kind == 0x64) discarded |= comment(file, position, next, path, comments);
                position = next;
            }
        }
        throw unsupported(path);
    }

    private static long segmentEnd(FileChannel file, long position, long limit, Path path) throws IOException {
        if (limit - position < 4) throw unsupported(path);
        byte[] length = read(file, position + 2, 2);
        int bytes = Byte.toUnsignedInt(length[0]) * 256 + Byte.toUnsignedInt(length[1]);
        if (bytes < 2 || bytes > limit - position - 2) throw unsupported(path);
        return position + 2 + bytes;
    }

    private static boolean comment(FileChannel file, long position, long end, Path path, List<String> comments) throws IOException {
        if (end - position < 6 || comments.size() >= 64) throw unsupported(path);
        byte[] registration = read(file, position + 4, 2);
        if (registration[0] != 0 || registration[1] != 1) return true;
        byte[] payload = read(file, position + 6, Math.toIntExact(end - position - 6));
        comments.add(java.util.HexFormat.of().formatHex(payload));
        return false;
    }

    private static Box box(FileChannel file, long position, long limit, Path path) throws IOException {
        if (limit - position < 8) throw unsupported(path);
        ByteBuffer head = ByteBuffer.wrap(read(file, position, 8));
        long length = Integer.toUnsignedLong(head.getInt());
        byte[] name = new byte[4]; head.get(name);
        long headerBytes = 8;
        if (length == 1) {
            if (limit - position < 16) throw unsupported(path);
            length = ByteBuffer.wrap(read(file, position + 8, 8)).getLong();
            headerBytes = 16;
        } else if (length == 0) length = limit - position;
        if (length < headerBytes || length > limit - position) throw unsupported(path);
        return new Box(new String(name, java.nio.charset.StandardCharsets.ISO_8859_1), position + headerBytes, position + length);
    }

    private static byte[] read(FileChannel file, long offset, int size) throws IOException {
        ByteBuffer buffer = ByteBuffer.allocate(size);
        while (buffer.hasRemaining()) {
            int count = file.read(buffer, offset + buffer.position());
            if (count < 0) throw new EOFException();
        }
        return buffer.array();
    }

    private static IOException unsupported(Path path) {
        return new VerifiedCopy.CopyFailure("jp2_unsupported_metadata", path);
    }
}
