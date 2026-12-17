package archivecompressor.engine;

import java.io.BufferedInputStream;
import java.io.DataInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;
import java.util.zip.CRC32;
import java.util.zip.DataFormatException;
import java.util.zip.Inflater;

import static java.nio.file.LinkOption.NOFOLLOW_LINKS;

final class ImageMetadata {
    private static final long PNG_SIGNATURE = 0x89504E470D0A1A0AL;
    private static final int MAX_PROFILE_BYTES = 16 * 1024 * 1024;
    private static final Set<String> PNG_CHUNKS = Set.of("IHDR", "PLTE", "IDAT", "IEND", "tRNS",
            "cHRM", "gAMA", "iCCP", "sBIT", "sRGB", "cICP", "mDCV", "cLLI", "bKGD", "hIST",
            "pHYs", "sPLT", "eXIf", "tIME", "iTXt", "tEXt", "zTXt");

    private ImageMetadata() {}

    static List<String> png(Path path) throws IOException {
        var metadata = new ArrayList<String>();
        byte[] buffer = new byte[64 * 1024];
        var digest = sha256();
        try (var input = open(path)) {
            if (input.readLong() != PNG_SIGNATURE) {
                throw failure(path);
            }
            while (true) {
                int bytes = input.readInt();
                byte[] type = new byte[4];
                input.readFully(type);
                String chunk = new String(type, StandardCharsets.US_ASCII);
                if (bytes < 0 || !chunk.matches("[A-Za-z]{4}") || chunk.equals("acTL")
                        || chunk.equals("fcTL") || chunk.equals("fdAT")
                        || !PNG_CHUNKS.contains(chunk) && (!Character.isLowerCase(chunk.charAt(0))
                                                          || !Character.isLowerCase(chunk.charAt(3)))) {
                    throw failure(path);
                }
                var crc = new CRC32();
                crc.update(type);
                if (chunk.equals("iCCP")) {
                    if (bytes > MAX_PROFILE_BYTES) {
                        throw failure(path);
                    }
                    byte[] profile = new byte[bytes];
                    input.readFully(profile);
                    crc.update(profile);
                    if (Integer.toUnsignedLong(input.readInt()) != crc.getValue()) {
                        throw failure(path);
                    }
                    metadata.add(chunk + ":" + pngProfile(profile, path, digest, buffer));
                    continue;
                }
                boolean checkContents = !chunk.equals("IDAT");
                for (int remaining = bytes; remaining > 0; ) {
                    if (Thread.currentThread().isInterrupted()) {
                        throw new InterruptedIOException("Image verification interrupted");
                    }
                    int count = Math.min(buffer.length, remaining);
                    input.readFully(buffer, 0, count);
                    crc.update(buffer, 0, count);
                    if (checkContents) {
                        digest.update(buffer, 0, count);
                    }
                    remaining -= count;
                }
                if (Integer.toUnsignedLong(input.readInt()) != crc.getValue()) {
                    throw failure(path);
                }
                if (checkContents) {
                    metadata.add(chunk + ":" + HexFormat.of().formatHex(digest.digest()));
                }
                if (chunk.equals("IEND")) {
                    if (input.read() != -1) {
                        throw failure(path);
                    }
                    return metadata;
                }
            }
        }
    }

    private static String pngProfile(byte[] data, Path path, MessageDigest digest, byte[] buffer) throws IOException {
        int separator = 0;
        while (separator < data.length && separator < 80 && data[separator] != 0) {
            separator++;
        }
        if (separator == 0 || separator == 80 || separator + 2 >= data.length || data[separator + 1] != 0) {
            throw failure(path);
        }
        int start = separator + 2;
        digest.update(data, 0, start);
        try (var inflater = new Inflater()) {
            inflater.setInput(data, start, data.length - start);
            int total = 0;
            while (!inflater.finished()) {
                int count = inflater.inflate(buffer);
                total += count;
                if (total > MAX_PROFILE_BYTES || count == 0 && !inflater.finished()) {
                    throw failure(path);
                }
                digest.update(buffer, 0, count);
            }
            if (total == 0 || inflater.getRemaining() != 0) {
                throw failure(path);
            }
            return HexFormat.of().formatHex(digest.digest());
        } catch (DataFormatException ex) {
            throw failure(path);
        }
    }

    static List<String> jpeg(Path path) throws IOException {
        var metadata = new ArrayList<String>();
        jpeg(path, metadata, false);
        return metadata;
    }

    static boolean validateJpegForEncoding(Path path) throws IOException {
        return jpeg(path, new ArrayList<>(), true);
    }

    private static boolean jpeg(Path path, List<String> metadata, boolean allowPreview) throws IOException {
        try (var input = open(path)) {
            if (input.readUnsignedShort() != 0xffd8) {
                throw failure(path);
            }
            JpegFrame frame = readJpegFrame(input, metadata, path, allowPreview);
            int next = input.read();
            if (next == -1) {
                return false;
            }
            if (allowPreview) {
                return true;
            }
            throw new VerifiedCopy.CopyFailure("jpeg_trailing_data", path);
        }
    }

    private record JpegFrame(int width, int height, byte[] exif) {}

    private static boolean isNv8Preview(DataInputStream input, int next, JpegFrame main, Path path) throws IOException {
        // The camera writes up to 15 zero bytes between the main image and its VGA preview.
        for (int padding = 0; next == 0 && padding < 15; padding++) {
            next = input.read();
        }
        if (next != 0xff || input.read() != 0xd8) {
            return false;
        }
        try {
            JpegFrame preview = readJpegFrame(input, new ArrayList<>(), path, false);
            return preview.width() == 640 && preview.height() == 480
                    && main.width() > preview.width() && main.height() > preview.height()
                    && main.width() * preview.height() == main.height() * preview.width()
                    && input.read() == -1;
        } catch (EOFException | VerifiedCopy.CopyFailure ex) {
            return false;
        }
    }

    private static JpegFrame readJpegFrame(DataInputStream input, List<String> metadata, Path path, boolean removeMpf) throws IOException {
        var digest = sha256();
        boolean scan = false;
        boolean sawScan = false;
        int width = 0;
        int height = 0;
        byte[] exif = null;
        while (true) {
            int marker = jpegMarker(input, scan, path);
            if (marker == 0xd9 && width > 0 && sawScan) {
                return new JpegFrame(width, height, exif);
            }
            if (marker < 0xc0 || marker == 0xd8 || marker == 0xd9) {
                throw failure(path);
            }
            int length = input.readUnsignedShort() - 2;
            if (length < 0) {
                throw failure(path);
            }
            byte[] data = new byte[length];
            input.readFully(data);
            switch (marker) {
                case 0xc0, 0xc1, 0xc2 -> {
                    if (width > 0 || length < 6 || data[0] != 8 || data[5] != 1 && data[5] != 3) {
                        throw failure(path);
                    }
                    height = Byte.toUnsignedInt(data[1]) << 8 | Byte.toUnsignedInt(data[2]);
                    width = Byte.toUnsignedInt(data[3]) << 8 | Byte.toUnsignedInt(data[4]);
                    if (height == 0 || width == 0) {
                        throw failure(path);
                    }
                }
                case 0xda -> sawScan = true;
                case 0xc4, 0xdb, 0xdd -> {
                    // Huffman, quantization and restart parameters belong to the image encoding.
                }
                default -> {
                    if (removeMpf && marker == 0xe2 && data.length >= 4
                            && data[0] == 'M' && data[1] == 'P' && data[2] == 'F' && data[3] == 0) {
                        break;
                    }
                    if (!supportedJpegMetadata(marker, data)) {
                        throw failure(path);
                    }
                    metadata.add(marker + ":" + HexFormat.of().formatHex(digest.digest(data)));
                    if (marker == 0xe1 && JpegMarkers.isExif(data)) {
                        exif = data;
                    }
                }
            }
            scan = marker == 0xda;
        }
    }

    private static int jpegMarker(DataInputStream input, boolean scan, Path path) throws IOException {
        while (true) {
            int current = input.readUnsignedByte();
            if (current == 0xff) {
                do {
                    current = input.readUnsignedByte();
                } while (current == 0xff);
                if (!scan || current != 0 && (current < 0xd0 || current > 0xd7)) {
                    return current;
                }
            } else if (!scan) {
                throw failure(path);
            }
            if (Thread.currentThread().isInterrupted()) {
                throw new InterruptedIOException("Image verification interrupted");
            }
        }
    }

    private static boolean supportedJpegMetadata(int marker, byte[] data) {
        String header = new String(data, 0, Math.min(40, data.length), StandardCharsets.ISO_8859_1);
        return switch (marker) {
            case 0xe0 -> header.startsWith("JFIF\0") || header.startsWith("JFXX\0");
            case 0xe1 -> header.startsWith("Exif\0\0") || header.startsWith("http://ns.adobe.com/xap/1.0/\0")
                    || header.startsWith("http://ns.adobe.com/xmp/extension/\0");
            case 0xe2 -> header.startsWith("ICC_PROFILE\0");
            case 0xed -> header.startsWith("Photoshop 3.0\0");
            case 0xee -> header.startsWith("Adobe");
            case 0xfe -> true;
            default -> false;
        };
    }

    private static DataInputStream open(Path path) throws IOException {
        return new DataInputStream(new BufferedInputStream(Files.newInputStream(path, NOFOLLOW_LINKS), 64 * 1024));
    }

    private static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 unavailable", ex);
        }
    }

    private static IOException failure(Path path) {
        return new VerifiedCopy.CopyFailure("image_unsupported_format", path);
    }
}
