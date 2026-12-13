package archivecompressor.cli;

import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.util.Objects;

public final class Main {
    private Main() {}

    public static void main(String[] args) {
        if (args.length == 1 && args[0].equals("--gui")) {
            archivecompressor.ui.DesktopMain.main(args);
            return;
        }
        String version = Objects.requireNonNullElse(Main.class.getPackage().getImplementationVersion(), "development");
        var out = new PrintWriter(System.out, true, StandardCharsets.UTF_8);
        var err = new PrintWriter(System.err, true, StandardCharsets.UTF_8);
        int code = Cli.run(args, out, err, version,
                (request, stdout, stderr) -> JobCommands.execute(request, stdout, stderr, version));
        System.exit(code);
    }
}
