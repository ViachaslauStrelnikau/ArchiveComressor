package archivecompressor.engine;

import java.io.IOException;
import java.net.SocketTimeoutException;
import java.nio.file.FileSystemException;
import java.util.Locale;

final class TransientIoRetry {
    static final int MAX_ATTEMPTS = 10;

    private TransientIoRetry() {}

    static long delayMillis(int failureNumber) {
        return switch (failureNumber) {
            case 1 -> 1_000;
            case 2 -> 2_000;
            case 3 -> 4_000;
            case 4 -> 8_000;
            default -> 10_000;
        };
    }

    static boolean isTransient(IOException error) {
        return errorCode(error) != null;
    }

    static String errorCode(IOException error) {
        if (error instanceof SocketTimeoutException) return "network_timeout";
        String text = error instanceof FileSystemException fileError ? fileError.getReason()
                : error instanceof java.io.FileNotFoundException ? error.getMessage() : null;
        if (text == null) return null;
        String reason = text.toLowerCase(Locale.ROOT);
        if (reason.contains("being used by another process") || reason.contains("занят другим процессом"))
            return "file_busy";
        if (reason.contains("network name is no longer available")
                || reason.contains("указанное сетевое имя более недоступно")
                || reason.contains("network connection was lost")
                || reason.contains("сетевое подключение было потеряно")) return "network_disconnected";
        return null;
    }
}
