package archivecompressor.engine;

import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.List;
import java.util.Locale;

public record ArchivePlan(ArchivePaths paths, List<Path> directories, List<FileTask> files, List<Issue> issues,
                          long sourceBytes, long usableBytes, long temporaryBytes) {
    public ArchivePlan {
        directories = List.copyOf(directories);
        files = List.copyOf(files);
        issues = List.copyOf(issues);
    }

    public long requiredBytes() {
        return Math.addExact(sourceBytes, temporaryBytes);
    }

    public record FileTask(Path relativePath, Path outputPath, long size, FileTime modified, Category category) {}

    public record Issue(Path relativePath, Reason reason) {}

    public enum Reason {
        REPARSE_POINT("Ссылка или точка повторной обработки."),
        SPECIAL_FILE("Объект не является обычным файлом."),
        ALTERNATE_STREAM("Найден дополнительный поток NTFS."),
        UNREADABLE("Не удалось прочитать файл или каталог."),
        NAME_COLLISION("Коллизия имён в выходном дереве."),
        DESTINATION_CONFLICT("Не удалось создать каталог в выходном дереве.");

        private final String message;

        Reason(String message) {
            this.message = message;
        }

        public String message() {
            return message;
        }
    }

    public enum Category {
        DOCUMENT, JPEG, PNG, VIDEO, OTHER, IMAGE;

        public String key() {
            return name().toLowerCase(Locale.ROOT);
        }

        boolean usesZip() {
            return this == DOCUMENT || this == OTHER;
        }

        static Category from(Path name) {
            String filename = name.toString();
            int dot = filename.lastIndexOf('.');
            String extension = dot < 0 ? "" : filename.substring(dot + 1).toLowerCase(Locale.ROOT);
            return switch (extension) {
                case "pdf", "doc", "docx", "xls", "xlsx", "ppt", "pptx", "odt", "ods", "odp", "rtf", "csv", "txt" -> DOCUMENT;
                case "jpg", "jpeg" -> JPEG;
                case "png" -> PNG;
                case "bmp", "gif", "tif", "tiff", "webp", "heic", "heif", "avif", "jxl", "jp2", "j2k",
                        "jpe", "jfif", "ico", "svg", "svgz", "psd", "tga", "dng", "cr2", "cr3", "nef", "arw",
                        "raf", "orf", "rw2" -> IMAGE;
                case "mp4", "mov", "mkv", "avi", "mpeg", "mpg", "webm", "m4v", "wmv", "mts", "m2ts",
                        "3gp", "3g2", "flv", "mxf", "vob", "ogv", "asf", "m2t", "rmvb" -> VIDEO;
                default -> OTHER;
            };
        }
    }
}
