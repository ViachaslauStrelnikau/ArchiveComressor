package archivecompressor.engine;

import org.junit.jupiter.api.Test;
import java.io.IOException;
import java.net.SocketTimeoutException;
import java.nio.file.AccessDeniedException;
import java.nio.file.FileSystemException;
import static org.junit.jupiter.api.Assertions.*;

class TransientIoRetryTest {
    @Test
    void identifiesOnlyKnownTransientFailures() {
        assertTrue(TransientIoRetry.isTransient(new SocketTimeoutException()));
        assertTrue(TransientIoRetry.isTransient(new FileSystemException("file", null,
                "The process cannot access the file because it is being used by another process")));
        assertTrue(TransientIoRetry.isTransient(new FileSystemException("file", null,
                "Указанное сетевое имя более недоступно")));
        assertTrue(TransientIoRetry.isTransient(new java.io.FileNotFoundException(
                "file (The specified network name is no longer available)")));
        assertFalse(TransientIoRetry.isTransient(new java.io.FileNotFoundException("file not found")));
        assertFalse(TransientIoRetry.isTransient(new AccessDeniedException("file")));
        assertFalse(TransientIoRetry.isTransient(new IOException("unknown failure")));
        assertFalse(TransientIoRetry.isTransient(new java.io.InterruptedIOException()));
    }

    @Test
    void usesBoundedBackoffAndTenTotalAttempts() {
        assertEquals(10, TransientIoRetry.MAX_ATTEMPTS);
        assertEquals(1_000, TransientIoRetry.delayMillis(1));
        assertEquals(2_000, TransientIoRetry.delayMillis(2));
        assertEquals(4_000, TransientIoRetry.delayMillis(3));
        assertEquals(8_000, TransientIoRetry.delayMillis(4));
        assertEquals(10_000, TransientIoRetry.delayMillis(9));
    }
}
