package io.github.jaeseongs95.opermand.store.storage;

import java.io.IOException;
import java.io.Serial;

/**
 * Raised by {@link PrivateFileVault#readBoundedRegularFile} when a regular file exceeds its configured byte limit.
 */
public final class BoundedFileTooLargeException extends IOException {

    @Serial
    private static final long serialVersionUID = 1L;

    private final long actualBytes;
    private final int maxBytes;

    public BoundedFileTooLargeException(long actualBytes, int maxBytes, String fileName) {
        super("File exceeds maximum allowed size (" + actualBytes + " > " + maxBytes + "): " + fileName);
        this.actualBytes = actualBytes;
        this.maxBytes = maxBytes;
    }

    public long actualBytes() {
        return actualBytes;
    }

    public int maxBytes() {
        return maxBytes;
    }
}
