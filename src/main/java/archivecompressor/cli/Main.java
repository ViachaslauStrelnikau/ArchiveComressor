package archivecompressor.cli;

import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.util.Objects;

public final class Main {
    private Main() {}

    public static void main(String[] args) {
        String version = Objects.requireNonNullElse(Main.class.getPackage().getImplementationVersion(), "development");
        var out = new PrintWriter(System.out, true, StandardCharsets.UTF_8);
        var err = new PrintWriter(System.err, true, StandardCharsets.UTF_8);
        int code = Cli.run(args, out, err, version, (request, stdout, stderr) -> {
            if (request.command() == Cli.Command.ANALYZE) {
                return AnalyzeCommand.execute(request, stdout, stderr);
            }
            stderr.println("Команда пока не подключена в этой сборке.");
            return 4;
        });
        System.exit(code);
    }
}
