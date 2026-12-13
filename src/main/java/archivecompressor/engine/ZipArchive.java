package archivecompressor.engine;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

import static java.nio.file.LinkOption.NOFOLLOW_LINKS;
import static java.nio.file.StandardOpenOption.TRUNCATE_EXISTING;
import static java.nio.file.StandardOpenOption.WRITE;

final class ZipArchive {
    record Prepared(CandidateFile candidate, Map<Long, String> sourceHashes) {}
    record Original(long bytes, String hash) {}

    static Prepared prepare(Path sevenZip, ArchivePaths roots, Path stage, Path archive, ZipJournal.Group group,
                            List<ZipJournal.Member> members, Consumer<String> progress) throws IOException {
        var sourceHashes = new LinkedHashMap<Long, String>();
        var originals = new LinkedHashMap<String, Original>();
        var list = new ArrayList<String>();
        Path parent = group.output().getParent();
        VerifiedCopy.ensureDirectory(roots.input(), parent, false);
        Path workingDirectory = parent == null ? roots.input() : roots.input().resolve(parent);
        for (var member : members) {
            if (!java.util.Objects.equals(member.source().relativePath().getParent(), parent)) {
                throw new IOException("Документ относится к другому каталогу.");
            }
            String name = member.source().relativePath().getFileName().toString();
            if (name.contains("\n") || name.contains("\r")) {
                throw new IOException("Имя файла нельзя передать в списке ZIP.");
            }
            String hash = VerifiedCopy.sourceHash(roots.input(), member.source());
            sourceHashes.put(member.ordinal(), hash);
            originals.put(name, new Original(member.source().size(), hash));
            list.add(".\\" + name);
        }

        Path listing = Files.createTempFile(stage, "zip-input-", ".txt");
        try {
            Files.write(listing, list, StandardCharsets.UTF_8);
            progress.accept("packing_zip");
            requireSuccess(ToolProcess.run(sevenZip, List.of("a", "-tzip", "-mm=Deflate", "-mx=9",
                    "-mcu=on", "-mmt=1", "-spd", "-scsUTF-8", archive.toString(), "@" + listing),
                    workingDirectory, Duration.ofHours(2)), archive);
            if (members.size() > 1 && Files.size(archive) >= group.bytes()) {
                throw new VerifiedCopy.CopyFailure("zip_no_savings", archive);
            }
            progress.accept("checking_zip");
            requireSuccess(ToolProcess.run(sevenZip, List.of("t", "-tzip", archive.toString()),
                    stage, Duration.ofHours(2)), archive);
            verifyMembers(archive, stage, originals);
            for (var member : members) {
                if (!sourceHashes.get(member.ordinal()).equals(VerifiedCopy.sourceHash(roots.input(), member.source()))) {
                    throw new VerifiedCopy.CopyFailure("source_changed", member.source().relativePath());
                }
            }
            try (var stored = FileChannel.open(archive, WRITE, NOFOLLOW_LINKS)) {
                stored.force(true);
            }
            return new Prepared(CandidateFile.inspect(archive), Map.copyOf(sourceHashes));
        } finally {
            Files.deleteIfExists(listing);
        }
    }

    private static void requireSuccess(ToolProcess.Result result, Path archive) throws IOException {
        if (result.exitCode() != 0) {
            throw new VerifiedCopy.CopyFailure("zip_tool_failed", archive);
        }
    }

    static void verifyMembers(Path archive, Path workspace, Map<String, Original> expected) throws IOException {
        var remaining = new HashMap<>(expected);
        try (var zip = new ZipFile(archive.toFile(), StandardCharsets.UTF_8)) {
            var entries = zip.entries();
            while (entries.hasMoreElements()) {
                ZipEntry member = entries.nextElement();
                Original original = remaining.remove(member.getName());
                if (original == null || member.isDirectory()
                        || member.getMethod() != ZipEntry.DEFLATED && member.getMethod() != ZipEntry.STORED) {
                    throw new VerifiedCopy.CopyFailure("zip_unexpected_entry", archive);
                }
                if (member.getSize() != original.bytes()) {
                    throw new VerifiedCopy.CopyFailure("zip_checksum_mismatch", archive);
                }
                Path extracted = Files.createTempFile(workspace, "zip-verify-", ".file");
                try {
                    try (var input = zip.getInputStream(member);
                         var output = Files.newOutputStream(extracted, WRITE, TRUNCATE_EXISTING, NOFOLLOW_LINKS)) {
                        byte[] buffer = new byte[64 * 1024];
                        long remainingBytes = original.bytes();
                        while (remainingBytes != 0) {
                            int count = input.read(buffer, 0, (int) Math.min(buffer.length, remainingBytes));
                            if (count < 0 || Thread.currentThread().isInterrupted()) {
                                throw new VerifiedCopy.CopyFailure("zip_checksum_mismatch", archive);
                            }
                            output.write(buffer, 0, count);
                            remainingBytes -= count;
                        }
                        if (input.read() != -1) {
                            throw new VerifiedCopy.CopyFailure("zip_checksum_mismatch", archive);
                        }
                    }
                    if (!VerifiedCopy.hash(extracted).equals(original.hash())) {
                        throw new VerifiedCopy.CopyFailure("zip_checksum_mismatch", archive);
                    }
                } finally {
                    Files.deleteIfExists(extracted);
                }
            }
        }
        if (!remaining.isEmpty()) {
            throw new VerifiedCopy.CopyFailure("zip_missing_entry", archive);
        }
    }
}
