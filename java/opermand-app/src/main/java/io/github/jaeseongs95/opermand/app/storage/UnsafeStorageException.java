package io.github.jaeseongs95.opermand.app.storage;

import java.io.Serial;
import java.util.Objects;

/**
 * A folder or a file that holds artifact bytes, output bytes, audit lines or private SSH files cannot be used for that: what is at the path is not a regular file or not a
 * folder, or the file store cannot make a new path private to its owner (it offers neither permission bits nor an access control list, or the owner-only rights could not be
 * set). Who may use an existing path, who owns it and whether it is a link are not reasons for it (decision). It is the one signal of the {@link PrivateStorage} rules;
 * each caller turns it into the refusal of its own contract. The text names the path and the reason, never the content.
 */
public final class UnsafeStorageException extends RuntimeException {

    @Serial
    private static final long serialVersionUID = 1L;

    /** Structured classification of why a storage path was rejected. */
    public enum Reason {
        OTHER,
        UNSAFE_PATH,
        LINK_OR_REPARSE,
        NOT_REGULAR_FILE,
        NOT_DIRECTORY,
        ACCESS_CONTROL
    }

    private final String path;
    private final Reason reasonKind;

    public UnsafeStorageException(String path, String reason) {
        this(path, Reason.OTHER, reason);
    }

    public UnsafeStorageException(String path, String reason, Throwable cause) {
        this(path, Reason.OTHER, reason, cause);
    }

    public UnsafeStorageException(String path, Reason reasonKind, String reason) {
        super("The storage " + path + " cannot be used: " + reason);
        this.path = path;
        this.reasonKind = Objects.requireNonNull(reasonKind, "reasonKind");
    }

    public UnsafeStorageException(String path, Reason reasonKind, String reason, Throwable cause) {
        super("The storage " + path + " cannot be used: " + reason, cause);
        this.path = path;
        this.reasonKind = Objects.requireNonNull(reasonKind, "reasonKind");
    }

    /** The path as text. */
    public String path() {
        return path;
    }

    /** Structured reason classification for callers that branch on why the storage path was refused. */
    public Reason reasonKind() {
        return reasonKind;
    }
}
