package archivecompressor.engine;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.function.LongConsumer;

import static java.nio.file.LinkOption.NOFOLLOW_LINKS;

record CandidateFile(long bytes, String sha256) {
    static CandidateFile inspect(Path path) throws IOException {
        return inspect(path, ignored -> {});
    }

    static CandidateFile inspect(Path path, LongConsumer progress) throws IOException {
        var attributes = Files.readAttributes(path, BasicFileAttributes.class, NOFOLLOW_LINKS);
        if (!attributes.isRegularFile() || attributes.isOther() || attributes.isSymbolicLink()) {
            throw new VerifiedCopy.CopyFailure("invalid_candidate", path);
        }
        return new CandidateFile(attributes.size(), VerifiedCopy.hash(path, progress));
    }
}
