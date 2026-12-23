package archivecompressor.cli;

import archivecompressor.engine.CompressionSettings;
import archivecompressor.engine.CompressionSettings.VideoQuality;
import archivecompressor.engine.Parallelism;

import java.io.PrintWriter;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.EnumMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.stream.Collectors;

final class Cli {
    private static final String PROGRAM = "archive-compress";
    private static final List<String> EXIT_CODES = List.of(
            "0   Успех",
            "2   Ошибка синтаксиса",
            "3   Обработка завершена с исключениями",
            "4   Команда недоступна в текущем состоянии",
            "5   Внутренняя ошибка",
            "10  Задание приостановлено",
            "130 Задание остановлено");

    enum Command {
        ANALYZE("Построить план и оценить место", Option.INPUT, Option.OUTPUT, Option.IMAGE, Option.VIDEO,
                Option.DOCUMENTS, Option.HIDDEN, Option.JOBS, Option.FORMAT),
        RUN("Выполнить новое задание", Option.INPUT, Option.OUTPUT, Option.IMAGE, Option.VIDEO,
                Option.DOCUMENTS, Option.HIDDEN, Option.VERIFY, Option.JOBS, Option.FORMAT),
        PAUSE("Запросить паузу и дождаться подтверждения", Option.OUTPUT, Option.FORMAT),
        RESUME("Возобновить задание из журнала", Option.OUTPUT, Option.VERIFY, Option.JOBS, Option.FORMAT),
        STATUS("Прочитать сохранённое состояние", Option.OUTPUT, Option.FORMAT);

        final String description;
        final List<Option> options;

        Command(String description, Option... options) {
            this.description = description;
            this.options = List.of(options);
        }
    }

    enum Format {
        TEXT, JSON, JSONL
    }

    private enum Option {
        INPUT("--input", "путь", "Исходная папка.", true),
        OUTPUT("--output", "путь", "Папка назначения.", true),
        IMAGE("--image-quality", "значение", "Качество JPEG от %d до %d или lossless. По умолчанию %d.".formatted(
                CompressionSettings.MIN_JPEG_QUALITY, CompressionSettings.MAX_JPEG_QUALITY,
                CompressionSettings.DEFAULT.jpegQuality().orElseThrow()), false),
        VIDEO("--video-quality", "пресет", "Пресеты " + choices(VideoQuality.values())
                + ". Режим fast пропускает VMAF. По умолчанию " + key(CompressionSettings.DEFAULT.videoQuality()) + ".", false),
        DOCUMENTS("--compress-documents", "on|off", "Сжимать документы в ZIP. По умолчанию on.", false),
        HIDDEN("--include-hidden", "on|off", "Обрабатывать скрытые файлы и папки. По умолчанию on.", false),
        VERIFY("--verify-output", "on|off", "Проверять выходные файлы и папки после обработки. По умолчанию off.", false),
        JOBS("--jobs", "значение", "auto или положительное целое, например 1 для последовательной обработки.", false),
        FORMAT("--format", "значение", "Формат " + choices(Format.values()) + ". По умолчанию text.", false);

        final String flag;
        final String value;
        final String description;
        final boolean required;

        Option(String flag, String value, String description, boolean required) {
            this.flag = flag;
            this.value = value;
            this.description = description;
            this.required = required;
        }

        String syntax() {
            return flag + " <" + value + ">";
        }
    }

    record Request(Command command, Optional<Path> input, Path output, Optional<CompressionSettings> compression,
                   Optional<Parallelism> jobs, Format format, boolean includeHidden, boolean verifyOutput) {}

    @FunctionalInterface
    interface Handler {
        int execute(Request request, PrintWriter out, PrintWriter err);
    }

    static int run(String[] args, PrintWriter out, PrintWriter err, String version, Handler handler) {
        if (args.length == 0 || args.length == 1 && help(args[0])) {
            printHelp(out, null);
            return 0;
        }
        if (args.length == 1 && args[0].equals("--version")) {
            out.println(PROGRAM + " " + version);
            return 0;
        }
        Command command = lookup(Command.values(), args[0]).orElse(null);
        if (command == null) {
            return usageError(err, null, "Неизвестная команда «" + args[0] + "».");
        }
        Request request;
        try {
            Map<Option, String> values = new EnumMap<>(Option.class);
            for (int i = 1; i < args.length; i++) {
                String argument = args[i];
                if (help(argument)) {
                    printHelp(out, command);
                    return 0;
                }
                Option option = command.options.stream().filter(candidate -> candidate.flag.equals(argument))
                        .findFirst().orElseThrow(() -> new IllegalArgumentException("Неизвестный ключ «" + argument + "»."));
                if (i + 1 == args.length || args[i + 1].startsWith("--") || help(args[i + 1]) || args[i + 1].isBlank()) {
                    throw new IllegalArgumentException("Для " + option.flag + " требуется значение.");
                }
                if (values.putIfAbsent(option, args[++i]) != null) {
                    throw new IllegalArgumentException("Ключ " + option.flag + " указан несколько раз.");
                }
            }
            request = request(command, values);
        } catch (IllegalArgumentException ex) {
            return usageError(err, command, ex.getMessage());
        }
        return handler.execute(request, out, err);
    }

    private static Request request(Command command, Map<Option, String> values) {
        for (Option option : command.options) {
            if (option.required && !values.containsKey(option)) {
                throw new IllegalArgumentException("Требуется ключ " + option.flag + ".");
            }
        }
        Path output = path(values.get(Option.OUTPUT), Option.OUTPUT);
        Optional<Path> input = Optional.ofNullable(values.get(Option.INPUT)).map(value -> path(value, Option.INPUT));
        Format format = selected(Format.values(), values.get(Option.FORMAT), Format.TEXT, Option.FORMAT);
        Optional<Parallelism> jobs = Optional.ofNullable(values.get(Option.JOBS)).map(Cli::parallelism);
        Optional<CompressionSettings> compression = Optional.empty();
        if (input.isPresent()) {
            jobs = jobs.or(() -> Optional.of(Parallelism.AUTO));
            VideoQuality video = selected(VideoQuality.values(), values.get(Option.VIDEO),
                    CompressionSettings.DEFAULT.videoQuality(), Option.VIDEO);
            String image = values.get(Option.IMAGE);
            OptionalInt quality = CompressionSettings.DEFAULT.jpegQuality();
            if ("lossless".equals(image)) {
                quality = OptionalInt.empty();
            } else if (image != null) {
                int parsed = decimal(image, Option.IMAGE);
                if (parsed < CompressionSettings.MIN_JPEG_QUALITY || parsed > CompressionSettings.MAX_JPEG_QUALITY) {
                    throw invalid(Option.IMAGE, image);
                }
                quality = OptionalInt.of(parsed);
            }
            compression = Optional.of(new CompressionSettings(quality, video, CompressionSettings.DEFAULT.jpegProgressive(),
                    CompressionSettings.DEFAULT.compressImages(),
                    toggle(values, Option.DOCUMENTS, CompressionSettings.DEFAULT.compressDocuments())));
        }
        return new Request(command, input, output, compression, jobs, format,
                toggle(values, Option.HIDDEN, true), toggle(values, Option.VERIFY, false));
    }

    private static boolean toggle(Map<Option, String> values, Option option, boolean defaultValue) {
        String value = values.get(option);
        if (value == null) {
            return defaultValue;
        }
        return switch (value) {
            case "on" -> true;
            case "off" -> false;
            default -> throw invalid(option, value);
        };
    }

    private static Parallelism parallelism(String value) {
        if (value.equals("auto")) {
            return Parallelism.AUTO;
        }
        int limit = decimal(value, Option.JOBS);
        if (limit < 1) {
            throw invalid(Option.JOBS, value);
        }
        return new Parallelism(OptionalInt.of(limit));
    }

    private static int decimal(String value, Option option) {
        if (value.chars().anyMatch(c -> c < '0' || c > '9')) {
            throw invalid(option, value);
        }
        try {
            return Integer.parseInt(value);
        } catch (NumberFormatException ex) {
            throw invalid(option, value);
        }
    }

    private static Path path(String value, Option option) {
        try {
            return Path.of(value);
        } catch (InvalidPathException ex) {
            throw invalid(option, value);
        }
    }

    private static <E extends Enum<E>> E selected(E[] values, String value, E defaultValue, Option option) {
        return value == null ? defaultValue : lookup(values, value).orElseThrow(() -> invalid(option, value));
    }

    private static <E extends Enum<E>> Optional<E> lookup(E[] values, String name) {
        return Arrays.stream(values).filter(value -> key(value).equals(name)).findFirst();
    }

    private static String key(Enum<?> value) {
        return value.name().toLowerCase(Locale.ROOT);
    }

    private static String choices(Enum<?>[] values) {
        return Arrays.stream(values).map(Cli::key).collect(Collectors.joining(", "));
    }

    private static IllegalArgumentException invalid(Option option, String value) {
        return new IllegalArgumentException("Недопустимое значение «" + value + "» для " + option.flag + ".");
    }

    private static boolean help(String argument) {
        return "--help".equals(argument) || "-h".equals(argument);
    }

    private static int usageError(PrintWriter err, Command command, String message) {
        err.println(message);
        err.println("Справка: " + PROGRAM + (command == null ? "" : " " + key(command)) + " --help");
        return 2;
    }

    private static void printHelp(PrintWriter out, Command command) {
        if (command == null) {
            out.println("Использование: " + PROGRAM + " <команда> [параметры]");
            for (Command item : Command.values()) {
                out.printf("  %-10s %s%n", key(item), item.description);
            }
            out.println("  --version  Показать версию");
            out.println("  --help, -h Показать справку");
            out.println("Пример: " + PROGRAM + " analyze --input \"D:\\Архив\" --output \"E:\\Копия\"");
        } else {
            String syntax = command.options.stream().map(option -> option.required
                    ? option.syntax() : "[" + option.syntax() + "]").collect(Collectors.joining(" "));
            out.println("Использование: " + PROGRAM + " " + key(command) + " " + syntax);
            out.println(command.description);
            for (Option option : command.options) {
                out.printf("  %-27s %s%s%n", option.syntax(), option.required ? "Обязательно. " : "", option.description);
            }
            if (command.options.contains(Option.JOBS)) {
                out.println(command == Command.RESUME ? "Без --jobs используется лимит из журнала." : "По умолчанию --jobs auto.");
            }
            out.println("  --help, -h                  Показать справку");
        }
        out.println("Коды завершения:");
        EXIT_CODES.forEach(code -> out.println("  " + code));
    }
}
