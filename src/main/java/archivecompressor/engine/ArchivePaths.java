package archivecompressor.engine;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;

import static java.nio.file.LinkOption.NOFOLLOW_LINKS;

public record ArchivePaths(Path input, Path output) {
    public static ArchivePaths resolve(Path input, Path output) throws IOException {
        Path source = input.toRealPath();
        Path target = resolveDestination(output);
        if (!Files.isDirectory(source)) {
            throw new IOException("Исходный путь не является папкой: " + source);
        }
        if (target.startsWith(source)) {
            throw new IOException("Выходная папка не может совпадать с входной или находиться внутри неё.");
        }
        if (source.startsWith(target)) {
            throw new IOException("Входная папка не может находиться внутри выходной.");
        }
        return new ArchivePaths(source, target);
    }

    public static Path resolveDestination(Path path) throws IOException {
        Path absolute = path.toAbsolutePath().normalize();
        Path parent = absolute;
        while (parent != null) {
            try {
                Files.readAttributes(parent, BasicFileAttributes.class, NOFOLLOW_LINKS);
            } catch (NoSuchFileException ex) {
                parent = parent.getParent();
                continue;
            }
            Path real = parent.toRealPath();
            if (!Files.isDirectory(real)) {
                throw new IOException("Путь назначения содержит элемент, который не является папкой: " + real);
            }
            return real.resolve(parent.relativize(absolute));
        }
        throw new IOException("Том назначения недоступен: " + absolute);
    }
}
