package archivecompressor.cli;

import archivecompressor.engine.ArchivePlan;
import archivecompressor.engine.ArchivePlanner;

import java.io.IOException;
import java.io.PrintWriter;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

final class AnalyzeCommand {
    private AnalyzeCommand() {}

    static ArchivePlan plan(Cli.Request request) throws IOException {
        return new ArchivePlanner().analyze(request.input().orElseThrow(), request.output(),
                request.jobs().orElseThrow(), request.includeHidden(), ignored -> {});
    }

    static int execute(Cli.Request request, PrintWriter out, PrintWriter err) {
        var output = new LinkedHashMap<String, Object>();
        output.put("schemaVersion", 1);
        output.put("command", "analyze");
        try {
            ArchivePlan plan = plan(request);
            output.put("event", "plan_ready");
            output.put("input", plan.paths().input().toString());
            output.put("destination", plan.paths().output().toString());
            output.put("files", plan.files().size());
            output.put("directories", plan.directories().size());
            output.put("sourceBytes", plan.sourceBytes());
            output.put("usableBytes", plan.usableBytes());
            output.put("temporaryBytes", plan.temporaryBytes());
            output.put("requiredBytes", plan.requiredBytes());
            output.put("types", countsByType(plan));
            output.put("issues", plan.issues().stream().map(issue -> Map.of(
                    "path", issue.relativePath().toString(),
                    "reason", issue.reason().name().toLowerCase(Locale.ROOT),
                    "message", issue.reason().message())).toList());
            if (request.format() == Cli.Format.TEXT) {
                printPlan(out, plan);
            } else {
                out.println(Json.encode(output));
            }
            return 0;
        } catch (IOException | SecurityException ex) {
            err.println(ex.getMessage());
            if (request.format() != Cli.Format.TEXT) {
                output.put("event", "summary");
                output.put("outcome", "unavailable");
                output.put("errorCode", "path_unavailable");
                output.put("message", ex.getMessage());
                out.println(Json.encode(output));
            }
            return 4;
        }
    }

    private static Map<String, Object> countsByType(ArchivePlan plan) {
        var counts = new EnumMap<ArchivePlan.Category, Long>(ArchivePlan.Category.class);
        var bytes = new EnumMap<ArchivePlan.Category, Long>(ArchivePlan.Category.class);
        for (var file : plan.files()) {
            counts.merge(file.category(), 1L, Long::sum);
            bytes.merge(file.category(), file.size(), Math::addExact);
        }
        Map<String, Object> result = new LinkedHashMap<>();
        for (var category : ArchivePlan.Category.values()) {
            result.put(category.key(), Map.of("files", counts.getOrDefault(category, 0L), "bytes", bytes.getOrDefault(category, 0L)));
        }
        return result;
    }

    private static void printPlan(PrintWriter out, ArchivePlan plan) {
        out.printf("План копирования: %d файлов, %d папок, %d байт.%n",
                plan.files().size(), plan.directories().size(), plan.sourceBytes());
        out.printf("Доступно %d байт. Оценка потребности %d байт, включая %d временных.%n",
                plan.usableBytes(), plan.requiredBytes(), plan.temporaryBytes());
        countsByType(plan).forEach((category, counts) -> {
            var totals = (Map<?, ?>) counts;
            out.printf("  %s: %s файлов, %s байт%n", category, totals.get("files"), totals.get("bytes"));
        });
        for (var issue : plan.issues()) {
            out.println(issue.relativePath() + " — " + issue.reason().message());
        }
    }
}
